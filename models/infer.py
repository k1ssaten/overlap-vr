"""Show finder landmarks and one pass of the stereo outline network."""
import argparse
from pathlib import Path

import cv2
import numpy as np
from ai_edge_litert.interpreter import Interpreter

ASSETS = Path(__file__).resolve().parents[1] / "apps/spatial/app/src/main/assets/ml"
WIDTH, HEIGHT, SIDE = 1624, 1232, 896
STRETCH = 1601 / HEIGHT
FRAME = np.array([WIDTH, HEIGHT], np.float32)


def run(model, **inputs):
    engine = Interpreter(model_path=str(ASSETS / model), num_threads=2)
    engine.allocate_tensors()
    for tensor in engine.get_input_details():
        data = inputs[tensor["name"]].astype(np.float32).reshape(tensor["shape"])
        engine.set_tensor(tensor["index"], data)
    engine.invoke()
    return {t["name"]: engine.get_tensor(t["index"])[0] for t in engine.get_output_details()}


def decode(score, points):
    # Nets.kt: the 9x9 peak test keeps ties. Only the inner 5x5 votes for landmarks.
    logits = score.reshape(224, 224)
    prob = np.where(logits < -2, 0, 1 / (1 + np.exp(-np.maximum(logits, -2))))
    peaks = (prob >= .4) & (prob == cv2.dilate(prob, np.ones((9, 9), np.uint8)))
    offsets = points.reshape(224, 224, 33)[..., :22]
    kept = []
    for y, x in sorted(zip(*np.where(peaks)), key=lambda p: -prob[p]):
        s = prob[y, x]
        xy = np.zeros((11, 2), np.float32)
        total = np.float32(0)
        for v in range(max(0, y - 2), min(224, y + 3)):
            for u in range(max(0, x - 2), min(224, x + 3)):
                w = prob[v, u]
                if w > .5 * s:
                    center = np.array([4 * u + 2, 4 * v + 2], np.float32)
                    xy += w * (offsets[v, u].reshape(11, 2) + center)
                    total += w
        xy /= total
        if all(np.linalg.norm(xy[0] - p[0]) > .4 * np.ptp(p, axis=0).max() for _, p in kept):
            kept.append((s, xy))
    return kept


def geometry(name):
    for row in (ASSETS / "station-shapes.txt").read_text().splitlines():
        label, _, values = row.partition("=")
        if label.strip() == name:
            return np.fromstring(values, sep=" ").reshape(-1, 3)
    raise ValueError(f"Unknown geometry: {name}")


def project(points, shape, stereo):
    # SelfCal.nominal() uses square pixels after stretching the rows. Assume a level camera.
    half, turn = np.deg2rad([35.2, 5])
    fx = WIDTH / (np.tan(half - turn) + np.tan(half + turn))
    fy = 1601 / (2 * np.tan(half))
    camera = np.array([[fx, 0, WIDTH / 2], [0, fy, 1601 / 2], [0, 0, 1]])
    ok, rotation, position = cv2.solvePnP(geometry("key"), points * [1, STRETCH],
                                          camera, None, flags=cv2.SOLVEPNP_SQPNP)
    if not ok:
        raise ValueError("No initial pose for these landmarks")
    housing = geometry("shape." + shape)[1:]  # Skip the lamp.
    xyz = housing @ cv2.Rodrigues(rotation)[0].T + position.ravel()
    if xyz[:, 2].min() < .3:
        raise ValueError("Housing too close to the camera")
    outlines = []
    for baseline in (0, .0636 if stereo else 0):
        uvz = (xyz - [baseline, 0, 0]) @ camera.T
        uv = uvz[:, :2] / uvz[:, 2:]
        if np.any(uv < 10) or np.any(uv > [WIDTH - 10, 1601 - 10]):
            raise ValueError("Housing too close to an image edge")
        ids = cv2.convexHull(uv.astype(np.float32), returnPoints=False).ravel()
        # As in Geo.hull, start at the leftmost point. Sample order matters.
        outlines.append(uv[np.roll(ids, -np.argmin(uv[ids, 0]))])
    return outlines


def sample(image, origin, zoom):
    # Look.kt: linear across columns, cubic down rows, with nine samples when shrinking.
    grid = np.arange(96) + .5
    shifts = np.array([-.6, 0, .6]) if zoom < .8 else np.array([0.])
    weights = np.exp(-.5 * (shifts / .42) ** 2)
    weights /= weights.sum()
    rgb = np.zeros((96, 96, 3))
    for dy, wy in zip(shifts, weights):
        y = (grid + dy - origin[1]) / zoom / STRETCH - .5
        j = np.floor(y).astype(int)
        t = y - j
        a = -.75
        w0 = a * t * (1 - t) ** 2
        w1 = ((a + 2) * t - a - 3) * t * t + 1
        w2 = ((a + 2) * (1 - t) - a - 3) * (1 - t) ** 2 + 1
        for dx, wx in zip(shifts, weights):
            x = (grid + dx - origin[0]) / zoom - .5
            i = np.floor(x).astype(int)
            f = (x - i)[:, None]
            color = np.zeros_like(rgb)
            for row, w in enumerate((w0, w1, w2, 1 - w0 - w1 - w2)):
                strip = image[(j + row - 1).clip(0, HEIGHT - 1)]
                left = strip[:, i.clip(0, WIDTH - 1)]
                right = strip[:, (i + 1).clip(0, WIDTH - 1)]
                color += w[:, None, None] * ((1 - f) * left + f * right)
            rgb += wx * wy * color.clip(0, 255)
    return (rgb - rgb.mean()) / (rgb.std(ddof=1) + 4)


def crop(image, hull, zoom):
    origin = 48 - zoom * (hull.min(0) + hull.max(0)) / 2
    vertices = hull * zoom + origin
    edges = np.roll(vertices, -1, axis=0) - vertices
    lengths = np.linalg.norm(edges, axis=1)
    end = lengths.cumsum()
    distance = (np.arange(40) + .5) * end[-1] / 40
    edge = np.searchsorted(end, distance)
    # Around the hull, sample 40 outward normals at equal arc-length intervals.
    direction = edges[edge] / lengths[edge, None]
    dots = vertices[edge] + direction * (distance - (end - lengths)[edge])[:, None]
    normals = direction[:, ::-1] * [1, -1]

    y, x = np.mgrid[:96, :96] + .5
    # The most restrictive edge supplies signed distance and normal at each pixel.
    offsets = x[..., None] * normals[:, 0] + y[..., None] * normals[:, 1] - (dots * normals).sum(1)
    dist = (offsets.max(2) / 8).clip(-2, 2)
    rgb = sample(image, origin, zoom)
    data = np.dstack((rgb, dist, normals[offsets.argmax(2)])).astype(np.float32)
    return data, origin, dots, normals


def read_map(output, patch, zoom):
    _, origin, dots, normals = patch
    # Bilinear interpolation at the 40 original points, on the half-size map.
    x, y = (dots / 2 - .5).T
    i, j = np.floor([x, y]).astype(int)
    grid = output.reshape(48, 48, 2)
    values = sum(grid[j + b, i + a] * ((1 - abs(x - i - a)) * (1 - abs(y - j - b)))[:, None]
                 for b in (0, 1) for a in (0, 1))
    outline = (dots + normals * (4 * values[:, :1]) - origin) / zoom
    return outline / [1, STRETCH], np.exp(values[:, 1].clip(-4, 4))


def picture(path):
    bgr = cv2.imread(str(path), cv2.IMREAD_COLOR)
    if bgr is None:
        raise SystemExit(f"Cannot read {path}")
    return cv2.cvtColor(cv2.resize(bgr, (WIDTH, HEIGHT)), cv2.COLOR_BGR2RGB)


def align(left, right, points, shape):
    hulls = project(points, shape, right is not None)
    zoom = 48 / max(np.ptp(h, axis=0).max() for h in hulls)
    first = crop(left, hulls[0], zoom)
    second = first if right is None else crop(right, hulls[1], zoom)
    maps = run("c3.tflite", first=first[0], second=second[0])
    outline, spread = read_map(maps["first_map"], first, zoom)
    _, other = read_map(maps["second_map"], second, zoom)
    return outline, np.median(np.r_[spread, other])


def annotate(canvas, number, score, points, outline):
    span = np.ptp(points, axis=0).max()
    radius = max(1, round(float(span) / 40))
    # OpenCV accepts coordinates with four fractional bits for small features.
    if outline is not None:
        line = np.rint(outline * 16).astype(np.int32)
        cv2.polylines(canvas, [line], True, (95, 255, 69), max(1, radius // 2), cv2.LINE_AA, 4)
    for i, p in enumerate(np.rint(points * 16).astype(int)):
        color = (0, 196, 255) if i else (255, 175, 45)
        size = radius if i else radius + max(1, radius // 2)
        cv2.circle(canvas, tuple(p), size * 16, color, -1, cv2.LINE_AA, 4)

    text = f"{number}  {score:.2f}"
    font = cv2.FONT_HERSHEY_SIMPLEX
    scale = float(np.clip(span / 160, .5, .75))
    (width, height), _ = cv2.getTextSize(text, font, scale, 1)
    x = np.clip(points[0, 0] - width / 2, 3, WIDTH - width - 3)
    y = max(height + 3, points[:, 1].min() - 8 - 2 * radius)
    label = (round(float(x)), round(float(y)))
    cv2.putText(canvas, text, label, font, scale, (20, 20, 20), 3, cv2.LINE_AA)
    cv2.putText(canvas, text, label, font, scale, (255, 255, 255), 1, cv2.LINE_AA)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("image", type=Path)
    parser.add_argument("--right", type=Path, help="rectified right image of the same scene")
    parser.add_argument("--shape", choices=["2.0-one-piece", "2.0-step", "1.0"], default="2.0-one-piece")
    parser.add_argument("-o", "--output", type=Path, default=Path("result.png"))
    args = parser.parse_args()
    if args.output.resolve() in {p.resolve() for p in (args.image, args.right) if p}:
        parser.error("Choose an output path different from the input")
    left = picture(args.image)
    right = picture(args.right) if args.right else None
    small = cv2.resize(left, (SIDE, SIDE))
    found = decode(**run("f4_896.tflite", image=small))[:4]
    canvas = cv2.cvtColor(left, cv2.COLOR_RGB2BGR)
    print(f"{len(found)} candidates in {WIDTH} x {HEIGHT} pixels")
    for number, (score, xy) in enumerate(found, 1):
        points = xy * FRAME / SIDE
        print(f"#{number} score {score:.4f}, landmarks (x, y)\n{points.round(2)}")
        try:
            outline, blur = align(left, right, points, args.shape)
        except ValueError as error:
            print(f"#{number} no outline: {error}")
            outline = None
        else:
            print(f"#{number} median spread {blur:.4f} crop px, below 0.6: {blur < .6}")
            print(f"Left outline (x, y)\n{outline.round(2)}")
        annotate(canvas, number, score, points, outline)
    if not cv2.imwrite(str(args.output), canvas):
        raise SystemExit(f"Cannot write {args.output}")


if __name__ == "__main__":
    main()
