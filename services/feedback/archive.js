// Accept only the ZIP profile written by Go's archive/zip. Never inflate on the Worker.
const entryName = /^(?:system\.txt|说明\.txt|summary\.json|sessions\.json|steamvr\.txt|pc\/(?:log|crash)\.txt(?:\.old)?|headset\/(?:log\.txt(?:\.old)?|(?:crash|exit)-(?:main|pose|anchors)\.txt)|numbers\/(?:measure|late)-[0-9]{13}\.txt|screenshots\/[123]\.png)$/;
const utf8 = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true });
const MiB = 1 << 20;

export function validArchive(bytes, diagnostics) {
  if (!bytes.length) return !diagnostics;
  if (bytes.length < 22) return false;
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.length);
  const u16 = i => view.getUint16(i, true);
  const u32 = i => view.getUint32(i, true);
  const end = bytes.length - 22;
  const count = u16(end + 10);
  let dir = u32(end + 16);
  if (u32(end) !== 0x06054b50 || u32(end + 4) || u16(end + 20) ||
      !count || count > 44 || count !== u16(end + 8) || dir + u32(end + 12) !== end) return false;

  const directory = dir;
  const names = new Set();
  let pos = 0, total = 0;
  for (let i = 0; i < count; i++) {
    if (dir + 46 > end || pos + 30 > directory ||
        u32(dir) !== 0x02014b50 || u32(pos) !== 0x04034b50 || u32(dir + 42) !== pos) return false;
    const n = u16(dir + 28), flags = u16(dir + 8), method = u16(dir + 10);
    const packed = u32(dir + 20), size = u32(dir + 24);
    const start = pos + 30 + n;
    // No extra fields, comments, external file attributes, encryption or hidden entries.
    if (n > 64 || dir + 46 + n > end || start + packed + 16 > directory ||
        (flags !== 8 && flags !== 0x808) || u32(dir + 30) || u16(dir + 34) || u32(dir + 38) ||
        u16(pos + 6) !== flags || u16(pos + 8) !== method || u16(pos + 26) !== n || u16(pos + 28)) return false;
    const name = utf8.decode(bytes.subarray(dir + 46, dir + 46 + n));
    if (!entryName.test(name) || names.has(name) ||
        utf8.decode(bytes.subarray(pos + 30, start)) !== name) return false;
    names.add(name);
    total += size;
    if (total > 80 * MiB) return false;
    if (name.startsWith("screenshots/")) {
      if (method !== 0 || size !== packed || size < 33 ||
          view.getUint32(start) !== 0x89504e47 || view.getUint32(start + 4) !== 0x0d0a1a0a ||
          view.getUint32(start + 8) !== 13 || view.getUint32(start + 12) !== 0x49484452) return false;
      const w = view.getUint32(start + 16), h = view.getUint32(start + 20);
      if (!w || !h || w > 8192 || h > 8192 || w * h > 16777216) return false;
    } else if (!diagnostics || method !== 8 || size > 3 * MiB ||
               (name === "summary.json" && size > 65536)) return false;
    pos = start + packed;
    if (u32(pos) !== 0x08074b50 || u32(pos + 4) !== u32(dir + 16) ||
        u32(pos + 8) !== packed || u32(pos + 12) !== size) return false;
    pos += 16;
    dir += 46 + n;
  }
  return dir === end && pos === directory && names.has("summary.json") === diagnostics;
}
