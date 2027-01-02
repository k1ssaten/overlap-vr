# Feedback service

The desktop app sends a report only when the user selects **Send**.
A Cloudflare Worker stores the text and optional ZIP file in a private R2 bucket.
D1 stores a hash of the app name and draft ID, daily counters and an index in date order.
The index contains no report text, contact details or attachments.
See [feedback fields](../../docs/development/feedback-fields.md) for the diagnostic format.

## Local tests

Use macOS or Linux with Python 3, Wrangler 4 and OpenSSL 3. From the repository root, run
`python3 services/feedback/test_worker.py`. The tests start a local HTTPS Worker
with temporary keys, a test certificate, an isolated home directory, local D1 and local R2.
No Cloudflare account is required.

The tests run [the feedback tool](../../tools/feedback) with `--local-port` to check
report listing, retrieval, archive validation and deletion. A report number alone
does not authorize access to a report.

## Client contract

Send a request only when the user selects **Send**. Use HTTPS and do not follow redirects.
The Worker rejects requests with an Origin header. There is no CORS access.

- `GET /health` gives HTTP 204 when both keys are set.
- `POST /v1/feedback` requires Content-Length, `Content-Type: application/vnd.feedback.v1`
  and `X-Draft-ID` with 16 random bytes as 32 lower-case hex digits.
- The body starts with a two-byte unsigned big-endian length. The next bytes are a UTF-8 JSON object
  of that length (up to 16 KiB). An optional ZIP file follows (up to 20 MiB).
- The JSON strings are `app`, `text` (1 to 2000 Unicode code points, no blank reports) and `contact`
  (0 to 200). Use a short ASCII app name. With diagnostics, also send `version`, `system` and
  `failure` from `summary.json`. Each group field can have up to 48 ASCII letters, digits, spaces,
  periods, plus signs, underscores or hyphens. Use an empty string for an unknown value.
- Use Go `archive/zip.Writer.Create` for diagnostic files. See [the accepted names](archive.js).
  For up to three manual screenshots, use `CreateHeader` with `zip.Store` and names
  `screenshots/1.png` through `screenshots/3.png`. Encode the pixels as 8-bit RGB or RGBA PNG
  without metadata. Limit each side to 8192 pixels and each image to 16777216 pixels.
  Without diagnostics, only screenshots can be in the ZIP. The Worker checks the ZIP structure
  and never expands it. The download tool checks the data again and limits the expanded files to 80 MiB.
- HTTP 200 returns a seven-character report number. Use the same draft ID when you retry an unchanged
  report. The first R2 write wins. A retry after a lost response gets the original number.
  HTTP 400 indicates invalid data, 413 indicates excess size, 429 indicates a daily limit,
  and 503 indicates an unavailable service.

## Limits and retention

Each IPv4 address or IPv6 /64 prefix can submit 20 uploads per UTC day.
The daily total is limited to 400 uploads or 1 GiB.
D1 counts accepted upload attempts before the R2 write. An existing receipt uses no additional quota.
The quota table stores a daily HMAC of the address or prefix. The hourly job removes entries from previous days.
The Worker stops access to reports after 90 days and removes expired index rows.
R2 object deletion depends on the bucket lifecycle rule.
