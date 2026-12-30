/**
 * RideBand v1 Protocol & Geo-Projection Unit Tests (Node.js)
 * Run via: `node scripts/test-protocol.mjs` or `npm test`
 */

import assert from 'node:assert/strict'
import {
  PROTOCOL_VERSION,
  BAND_WIDTH,
  BAND_HEIGHT,
  MAX_FRAME_BYTES,
  crc32,
  base64ToBytes,
  FrameAssembler,
  projectGeoToPixel,
  makeEnvelope,
  parseEnvelope,
  formatTelemetry
} from '../src/common/protocol.js'

let passed = 0
let failed = 0

function test(name, fn) {
  try {
    fn()
    console.log(`  PASS  ${name}`)
    passed++
  } catch (err) {
    console.error(`  FAIL  ${name}`)
    console.error('       ', err.stack || err.message)
    failed++
  }
}

function approxEqual(actual, expected, eps = 1e-4, msg = '') {
  assert.ok(
    Math.abs(actual - expected) <= eps,
    `${msg} expected ${expected} ± ${eps}, got ${actual}`
  )
}

function splitToBase64Chunks(bytes, chunkSize) {
  const chunks = []
  for (let off = 0; off < bytes.length; off += chunkSize) {
    const slice = bytes.subarray(off, Math.min(bytes.length, off + chunkSize))
    chunks.push(Buffer.from(slice).toString('base64'))
  }
  return chunks
}

console.log('\nRideBand v1 Band-App Protocol Tests\n')

// ---------------------------------------------------------------------------
// 1. CRC32 tests
// ---------------------------------------------------------------------------
test('crc32: empty buffer equals 0x00000000', () => {
  assert.equal(crc32(new Uint8Array(0)), 0)
})

test('crc32: IEEE 802.3 standard vector "123456789" === 0xCBF43926', () => {
  const bytes = new TextEncoder().encode('123456789')
  assert.equal(crc32(bytes), 0xcbf43926)
})

test('crc32: returns unsigned 32-bit int and detects single-bit flip', () => {
  const data = new Uint8Array(512)
  for (let i = 0; i < data.length; i++) data[i] = (i * 73 + 19) & 0xff
  const c1 = crc32(data)
  assert.ok(c1 >= 0 && c1 <= 0xffffffff)
  data[250] ^= 0x01
  const c2 = crc32(data)
  assert.notEqual(c1, c2)
})

// ---------------------------------------------------------------------------
// 2. Pure-JS Base64 decoder tests
// ---------------------------------------------------------------------------
test('base64ToBytes: handles empty, 1-byte, 2-byte, and 3-byte padding cases', () => {
  assert.deepEqual(base64ToBytes(''), new Uint8Array([]))
  assert.deepEqual(base64ToBytes('Zg=='), new Uint8Array([0x66])) // "f"
  assert.deepEqual(base64ToBytes('Zm8='), new Uint8Array([0x66, 0x6f])) // "fo"
  assert.deepEqual(base64ToBytes('Zm9v'), new Uint8Array([0x66, 0x6f, 0x6f])) // "foo"
})

test('base64ToBytes: round-trips all 256 byte values cleanly', () => {
  const allBytes = new Uint8Array(256)
  for (let i = 0; i < 256; i++) allBytes[i] = i
  const b64 = Buffer.from(allBytes).toString('base64')
  const decoded = base64ToBytes(b64)
  assert.deepEqual(decoded, allBytes)
})

test('base64ToBytes: tolerates embedded whitespace and newlines', () => {
  const expected = new TextEncoder().encode('RideBand Band 11 Navigation!')
  const b64 = Buffer.from(expected).toString('base64')
  const wrapped = b64.slice(0, 8) + '\r\n ' + b64.slice(8, 16) + '\t\n' + b64.slice(16)
  assert.deepEqual(base64ToBytes(wrapped), expected)
})

test('base64ToBytes: rejects invalid characters and malformed length', () => {
  assert.throws(() => base64ToBytes('abc!'))
  assert.throws(() => base64ToBytes('abc'))
  assert.throws(() => base64ToBytes('Zg==A'))
})

// ---------------------------------------------------------------------------
// 3. FrameAssembler tests
// ---------------------------------------------------------------------------
const sampleAnchor = {
  lat: 37.774929,
  lon: -122.419416,
  mpp: 1.1943,
  bearing: 42.0,
  rx: 106,
  ry: 340,
  zoom: 16,
  hu: true
}

function makeFakePngBytes(size) {
  const buf = new Uint8Array(size)
  // PNG signature header
  const sig = [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]
  for (let i = 0; i < Math.min(sig.length, size); i++) buf[i] = sig[i]
  for (let i = sig.length; i < size; i++) buf[i] = (i * 31 + 7) & 0xff
  return buf
}

test('FrameAssembler: normal in-order chunk assembly & CRC verification', () => {
  const raw = makeFakePngBytes(9840)
  const expectedCrc = crc32(raw)
  const parts = splitToBase64Chunks(raw, 2400)
  assert.equal(parts.length, 5)

  const asm = new FrameAssembler()
  const bRes = asm.begin({
    fid: 7,
    fmt: 'png',
    bytes: raw.length,
    chunks: parts.length,
    w: BAND_WIDTH,
    h: BAND_HEIGHT,
    anchor: sampleAnchor
  })
  assert.equal(bRes.ok, true)

  parts.forEach((d, i) => {
    const cRes = asm.addChunk({ fid: 7, i, n: parts.length, d })
    assert.equal(cRes.ok, true)
  })

  const endRes = asm.finish({ fid: 7, crc: expectedCrc })
  assert.equal(endRes.ok, true)
  assert.equal(endRes.fid, 7)
  assert.deepEqual(endRes.missing, [])
  assert.equal(endRes.err, null)
  assert.deepEqual(endRes.bytes, raw)
  assert.deepEqual(endRes.anchor, sampleAnchor)
})

test('FrameAssembler: handles out-of-order chunks cleanly', () => {
  const raw = makeFakePngBytes(7000)
  const parts = splitToBase64Chunks(raw, 2000)
  const order = [2, 0, 3, 1]

  const asm = new FrameAssembler()
  asm.begin({
    fid: 12,
    fmt: 'png',
    bytes: raw.length,
    chunks: parts.length,
    w: BAND_WIDTH,
    h: BAND_HEIGHT,
    anchor: sampleAnchor
  })

  for (const idx of order) {
    const res = asm.addChunk({ fid: 12, i: idx, n: parts.length, d: parts[idx] })
    assert.equal(res.ok, true)
  }

  const endRes = asm.finish({ fid: 12, crc: crc32(raw) })
  assert.equal(endRes.ok, true)
  assert.deepEqual(endRes.bytes, raw)
})

test('FrameAssembler: detects missing chunks and succeeds after selective retry', () => {
  const raw = makeFakePngBytes(10500)
  const parts = splitToBase64Chunks(raw, 2400)
  assert.equal(parts.length, 5)

  const asm = new FrameAssembler()
  asm.begin({
    fid: 19,
    fmt: 'png',
    bytes: raw.length,
    chunks: parts.length,
    w: BAND_WIDTH,
    h: BAND_HEIGHT,
    anchor: sampleAnchor
  })

  // Drop chunks 1 and 3 on first pass
  for (const idx of [0, 2, 4]) {
    assert.equal(asm.addChunk({ fid: 19, i: idx, n: parts.length, d: parts[idx] }).ok, true)
  }

  const firstEnd = asm.finish({ fid: 19, crc: crc32(raw) })
  assert.equal(firstEnd.ok, false)
  assert.deepEqual(firstEnd.missing, [1, 3])

  // Retransmit only missing chunks (plus duplicate chunk 0 to verify idempotency)
  assert.equal(asm.addChunk({ fid: 19, i: 0, n: parts.length, d: parts[0] }).ok, true)
  assert.equal(asm.addChunk({ fid: 19, i: 1, n: parts.length, d: parts[1] }).ok, true)
  assert.equal(asm.addChunk({ fid: 19, i: 3, n: parts.length, d: parts[3] }).ok, true)

  const secondEnd = asm.finish({ fid: 19, crc: crc32(raw) })
  assert.equal(secondEnd.ok, true)
  assert.deepEqual(secondEnd.missing, [])
  assert.deepEqual(secondEnd.bytes, raw)
})

test('FrameAssembler: rejects CRC mismatch cleanly', () => {
  const raw = makeFakePngBytes(4096)
  const parts = splitToBase64Chunks(raw, 2048)

  const asm = new FrameAssembler()
  asm.begin({
    fid: 25,
    fmt: 'png',
    bytes: raw.length,
    chunks: parts.length,
    w: BAND_WIDTH,
    h: BAND_HEIGHT,
    anchor: sampleAnchor
  })

  parts.forEach((d, i) => asm.addChunk({ fid: 25, i, n: parts.length, d }))

  const badCrc = (crc32(raw) ^ 0x12345678) >>> 0
  const endRes = asm.finish({ fid: 25, crc: badCrc })
  assert.equal(endRes.ok, false)
  assert.deepEqual(endRes.missing, [])
  assert.equal(endRes.err, 'crc_mismatch')
  assert.equal(endRes.bytes, null)
})

test('FrameAssembler: enforces 64 KB OOM guard on MAP_BEGIN and MAP_CHUNK', () => {
  const asm = new FrameAssembler()

  // Guard 1: declared bytes > 64 KB
  const beginTooBig = asm.begin({
    fid: 99,
    fmt: 'png',
    bytes: MAX_FRAME_BYTES + 1,
    chunks: 30,
    w: BAND_WIDTH,
    h: BAND_HEIGHT,
    anchor: sampleAnchor
  })
  assert.equal(beginTooBig.ok, false)
  assert.equal(beginTooBig.err, 'frame_too_large')

  // Guard 2: deceptive MAP_BEGIN declares small size, but chunks exceed 64 KB
  const okBegin = asm.begin({
    fid: 100,
    fmt: 'png',
    bytes: 40000,
    chunks: 3,
    w: BAND_WIDTH,
    h: BAND_HEIGHT,
    anchor: sampleAnchor
  })
  assert.equal(okBegin.ok, true)

  const bigChunk = Buffer.from(new Uint8Array(25000)).toString('base64')
  assert.equal(asm.addChunk({ fid: 100, i: 0, n: 3, d: bigChunk }).ok, true)
  assert.equal(asm.addChunk({ fid: 100, i: 1, n: 3, d: bigChunk }).ok, true)
  const third = asm.addChunk({ fid: 100, i: 2, n: 3, d: bigChunk })
  assert.equal(third.ok, false)
  assert.equal(third.err, 'frame_too_large')

  // Active frame must be cleared after OOM abort
  const endAfterAbort = asm.finish({ fid: 100, crc: 0 })
  assert.equal(endAfterAbort.ok, false)
  assert.equal(endAfterAbort.err, 'unknown_fid')
})

// ---------------------------------------------------------------------------
// 4. Geo-to-Pixel Projection tests (protocol-v1.md exact math)
// ---------------------------------------------------------------------------
const baseAnchor = {
  lat: 37.7749,
  lon: -122.4194,
  mpp: 2.0, // 2 meters per pixel
  bearing: 0,
  w: 212,
  h: 520
}

// Helper: offset lat/lon by exact meters North and East at anchor.lat
function offsetMeters(anchor, northM, eastM) {
  const lat = anchor.lat + northM / 111320.0
  const lon =
    anchor.lon + eastM / (111320.0 * Math.cos((anchor.lat * Math.PI) / 180))
  return { lat, lon }
}

test('projectGeoToPixel: anchor center projects to (106, 260)', () => {
  const p = projectGeoToPixel(baseAnchor, baseAnchor.lat, baseAnchor.lon, 45)
  approxEqual(p.px, 106, 1e-6)
  approxEqual(p.py, 260, 1e-6)
  approxEqual(p.arrowDeg, 45, 1e-6)
  assert.equal(p.inBounds, true)
})

test('projectGeoToPixel: North-Up (bearing 0°) axes & arrow angle', () => {
  // 40m North, 20m East at 2 mpp => dy = -20px, dx = +10px
  const pt = offsetMeters(baseAnchor, 40, 20)
  const p = projectGeoToPixel(baseAnchor, pt.lat, pt.lon, 270)
  approxEqual(p.px, 116, 1e-4)
  approxEqual(p.py, 240, 1e-4)
  approxEqual(p.arrowDeg, 270, 1e-6)
  assert.equal(p.inBounds, true)
})

test('projectGeoToPixel: Heading-Up 90° (East is up, North is left)', () => {
  const a90 = { ...baseAnchor, bearing: 90 }
  // Move 60m East => straight UP by 30px (px=106, py=230)
  const ptEast = offsetMeters(a90, 0, 60)
  const pEast = projectGeoToPixel(a90, ptEast.lat, ptEast.lon, 90)
  approxEqual(pEast.px, 106, 1e-4)
  approxEqual(pEast.py, 230, 1e-4)
  approxEqual(pEast.arrowDeg, 0, 1e-6)

  // Move 40m North => straight LEFT by 20px (px=86, py=260), heading 45° => arrow 315°
  const ptNorth = offsetMeters(a90, 40, 0)
  const pNorth = projectGeoToPixel(a90, ptNorth.lat, ptNorth.lon, 45)
  approxEqual(pNorth.px, 86, 1e-4)
  approxEqual(pNorth.py, 260, 1e-4)
  approxEqual(pNorth.arrowDeg, 315, 1e-6)
})

test('projectGeoToPixel: Heading-Up 180° (South is up, East is left)', () => {
  const a180 = { ...baseAnchor, bearing: 180 }
  // Move 50m South (-50m North) and 20m East => py = 260 - 25 = 235, px = 106 - 10 = 96
  const pt = offsetMeters(a180, -50, 20)
  const p = projectGeoToPixel(a180, pt.lat, pt.lon, 200)
  approxEqual(p.px, 96, 1e-4)
  approxEqual(p.py, 235, 1e-4)
  approxEqual(p.arrowDeg, 20, 1e-6)
})

test('projectGeoToPixel: Heading-Up 45° (NE is up, SE is right)', () => {
  const a45 = { ...baseAnchor, bearing: 45 }
  const d = 100 // 100m along NE => 50px strictly UP
  const s = d * Math.SQRT1_2
  const ptNE = offsetMeters(a45, s, s)
  const pNE = projectGeoToPixel(a45, ptNE.lat, ptNE.lon, 45)
  approxEqual(pNE.px, 106, 1e-4)
  approxEqual(pNE.py, 210, 1e-4)
  approxEqual(pNE.arrowDeg, 0, 1e-6)

  // 80m along SE (bearing 135°) => 40px strictly RIGHT
  const s2 = 80 * Math.SQRT1_2
  const ptSE = offsetMeters(a45, -s2, s2)
  const pSE = projectGeoToPixel(a45, ptSE.lat, ptSE.lon, 135)
  approxEqual(pSE.px, 146, 1e-4)
  approxEqual(pSE.py, 260, 1e-4)
  approxEqual(pSE.arrowDeg, 90, 1e-6)
})

test('projectGeoToPixel: out-of-bounds detection', () => {
  // 400m East at 2 mpp => px = 106 + 200 = 306 (> 212)
  const ptFarEast = offsetMeters(baseAnchor, 0, 400)
  const pFar = projectGeoToPixel(baseAnchor, ptFarEast.lat, ptFarEast.lon, 90)
  assert.equal(pFar.inBounds, false)

  // 700m South at 2 mpp => py = 260 + 350 = 610 (> 520)
  const ptFarSouth = offsetMeters(baseAnchor, -700, 0)
  const pSouth = projectGeoToPixel(baseAnchor, ptFarSouth.lat, ptFarSouth.lon, 180)
  assert.equal(pSouth.inBounds, false)
})

// ---------------------------------------------------------------------------
// 5. Envelope helpers
// ---------------------------------------------------------------------------
test('makeEnvelope & parseEnvelope: round-trip HELLO_ACK, MAP_ACK, CMD, PONG', () => {
  const cases = [
    ['HELLO_ACK', 1, { ok: true, model: 'xiaomi_band_11', w: 212, h: 520, keepOn: true, zoom: 16, hu: true }],
    ['MAP_ACK', 2, { fid: 7, ok: true, missing: [] }],
    ['CMD', 3, { cmd: 'zoom_in' }],
    ['PONG', 4, { nonce: 10293 }]
  ]

  for (const [t, seq, p] of cases) {
    const env = makeEnvelope(t, seq, p)
    assert.equal(env.v, PROTOCOL_VERSION)
    assert.equal(env.t, t)
    assert.equal(env.seq, seq)
    assert.equal(typeof env.ts, 'number')
    assert.deepEqual(env.p, p)

    const parsed = parseEnvelope(JSON.stringify(env))
    assert.deepEqual(parsed, env)
  }

  assert.equal(parseEnvelope('not-json'), null)
  assert.equal(parseEnvelope(JSON.stringify({ v: 2, t: 'POS', p: {} })), null)
})

// ---------------------------------------------------------------------------
// 6. Speed unit & Bike BMS/Fardriver telemetry pill tests
// ---------------------------------------------------------------------------
test('formatTelemetry: defaults to MPH and unlinked hides BMS pill', () => {
  const t = formatTelemetry({ spd: 24.5, mode: 'free' })
  assert.equal(t.speedUnit, 'MPH')
  assert.equal(t.hasBikeTelemetry, false)
  assert.equal(t.bmsText, '')
})

test('formatTelemetry: honors km/h unit and renders Tron Cyan BMS pill', () => {
  const t = formatTelemetry({
    spd: 42,
    unit: 'km/h',
    bikeLinked: true,
    soc: 84,
    volts: 78.4,
    kw: 2.38
  })
  assert.equal(t.speedUnit, 'KM/H')
  assert.equal(t.hasBikeTelemetry, true)
  assert.equal(t.bmsText, '84% \u00b7 2.4kW')
  assert.equal(t.bmsTextColor, '#1FE0FA')
})

test('formatTelemetry: amber <= 30% SoC, red <= 15% SoC, green + R on regen', () => {
  const amber = formatTelemetry({ bikeLinked: true, soc: 30, kw: 1.5, unit: 'mph' })
  assert.equal(amber.speedUnit, 'MPH')
  assert.equal(amber.bmsText, '30% \u00b7 1.5kW')
  assert.equal(amber.bmsTextColor, '#F5A623')

  const red = formatTelemetry({ bikeLinked: true, soc: 15, kw: 0.8 })
  assert.equal(red.bmsText, '15% \u00b7 0.8kW')
  assert.equal(red.bmsTextColor, '#FF3D3D')

  const regen = formatTelemetry({ bikeLinked: true, soc: 72, kw: -1.24 })
  assert.equal(regen.bmsText, '72% \u00b7 1.2kW R')
  assert.equal(regen.bmsTextColor, '#2EE59D')

  const negSoc = formatTelemetry({ bikeLinked: true, soc: -1, kw: 2.0 })
  assert.equal(negSoc.hasBikeTelemetry, false)
})

console.log(`\nResults: ${passed} passed, ${failed} failed\n`)
if (failed > 0) {
  process.exit(1)
}
