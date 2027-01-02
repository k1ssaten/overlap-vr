# Base station recognition

[简体中文](README.zh-CN.md) | **English**

The [headset assets](../apps/spatial/app/src/main/assets/ml/) contain two LiteRT models.
The finder locates base stations in a color image. The aligner measures how far a proposed
housing outline must move in each eye. The headset fits a pose to these measurements
from several viewpoints.

## Run the example

Start in the repository root with Python 3.13. These packages are for the example only.

```sh
python3.13 -m venv .venv
. .venv/bin/activate
python -m pip install -r models/requirements.txt
python models/infer.py models/example-left.jpg --right models/example-right.jpg -o result.png
```

This stereo pair shows a rendered room with [CC0 assets from Poly Haven](MATERIALS.md).
The image below shows the program output with both stations enlarged on the right.

![The complete view and enlargements of both base stations with landmarks and outlines](result.jpg)

| Candidate in the left image | Finder score | Median spread (crop pixels) |
|---|---:|---:|
| 1 · right corner | 0.9030 | 0.2705 |
| 2 · left corner | 0.7772 | 0.4138 |

Blue marks the tracking origin. Yellow marks the other ten landmarks. Green shows
the corrected outline. The program prints the scores and coordinates for each candidate,
including 40 outline points when the fit succeeds. Coordinates refer to the 1624 × 1232
output, with x to the right and y down. The last digits can vary between runtimes.

Use a rectified pair with a level camera. The example uses the nominal field of view
and 63.6 mm baseline of the PICO Space Pro. Omit `--right` to repeat the left view
with a zero baseline. This mode gives no stereo depth. The same housing template
applies to all candidates. The default is `2.0-one-piece`. Use `--shape 2.0-step`
or `--shape 1.0` to try a different housing.

## Finder

[`Nets.kt`](../apps/spatial/pico/src/main/kotlin/Nets.kt) defines the tensor names and decoding.
[`Eyes.kt`](../apps/spatial/app/src/main/kotlin/Eyes.kt) uses the left image.
All tensors use float32 and row-major order.

| `f4_896.tflite` | Shape | Values |
|---|---|---|
| `image` | 1 × 896 × 896 × 3 | RGB, 0 to 255. Resize the full frame with pixel centers aligned. |
| `score` | 1 × 50176 × 1 | One logit per cell of a 224 × 224 grid. |
| `points` | 1 × 50176 × 33 | Eleven (x, y) offsets from the cell center in input pixels, then eleven unused spread values. |

Apply sigmoid to each logit. The app sets scores below logit −2 to zero. Keep local maxima
of at least 0.4 in 9 × 9 neighborhoods. In the central 5 × 5 cells, average the landmarks
with score weights over cells above half the peak score. Each cell spans four pixels.
In descending score order, reject an origin within 0.4 times a retained detection's larger
landmark span. The [headset](../apps/spatial/core/src/main/kotlin/Sightings.kt) takes up to four.

## Aligner

[`Look.kt`](../apps/spatial/core/src/main/kotlin/Look.kt) defines the crops and map sampling.
The `key` row of `station-shapes.txt` gives the 11 landmarks in station coordinates, in meters.
Each `shape.*` row starts with the lamp coordinates (`NaN NaN NaN` for 1.0), followed by housing points.
The example uses OpenCV's PnP solver to project the housing from the landmarks. It scales both crops
so the larger projected span is 48 crop pixels. It samples 40 equally spaced points along each convex hull.

| `c3.tflite` | Shape per eye | Values |
|---|---|---|
| `first`, `second` | 1 × 9216 × 6 | Left, then right. Each pixel in a 96 × 96 crop has normalized RGB, signed distance and the outward normal (x, y). |
| `first_map`, `second_map` | 1 × 2304 × 2 | Each cell of the 48 × 48 grid gives a normal displacement and a log spread. |

Subtract the mean of all RGB values in one crop and divide by the sample standard deviation
plus 4. Divide distance by 8 and clamp it to [−2, 2]. Normal components are in [−1, 1].
Interpolate both output channels at the 40 points. Multiply displacement by 4 to get
crop pixels. Clamp log spread to [−4, 4] and exponentiate. The [app's clarity test](../apps/spatial/core/src/main/kotlin/Judge.kt)
passes if the median spread across both eyes is below 0.6 crop pixels.

The example makes one pass per candidate. The app also uses head motion, calibrated
cameras, repeated fits and comparisons between housings. A reflection can look like a
second station. A single view can give the wrong orientation even with a low spread.
Tests for Base Station 1.0 used synthetic images only.

## Training and sources

Training used rendered base stations with changes in pose, lighting, blur and occlusion.
The finder learned from landmarks and look-alike objects. The aligner learned to correct
perturbed outlines in pairs of renders. Backgrounds came from [Poly Haven](https://polyhaven.com/)
indoor panoramas (CC0). Station shapes came from [Valve's CAD files](https://github.com/ValveSoftware/IndexHardware)
and SteamVR base station models.

## License

Code: [MIT](../LICENSE). Recognition models and station shapes: [CC BY-NC-SA 4.0](LICENSE).
