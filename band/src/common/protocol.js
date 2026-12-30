/**
 * RideBand v1 Wire Protocol & Geo-Projection Helpers
 *
 * Pure ES module compatible with both Xiaomi Vela QuickJS (no browser `atob`
 * or Node `Buffer` dependencies) and Node.js for unit testing.
 */

export const PROTOCOL_VERSION = 1
export const BAND_WIDTH = 212
export const BAND_HEIGHT = 520
export const MAX_FRAME_BYTES = 65536 // 64 KB OOM guard for Band 11
export const METERS_PER_DEG_LAT = 111320.0

// Precomputed IEEE 802.3 CRC32 lookup table (polynomial 0xEDB88320)
const CRC32_TABLE = new Uint32Array(256)
for (let i = 0; i < 256; i++) {
  let c = i
  for (let k = 0; k < 8; k++) {
    c = (c & 1) !== 0 ? 0xedb88320 ^ (c >>> 1) : c >>> 1
  }
  CRC32_TABLE[i] = c >>> 0
}

/**
 * Unsigned IEEE 802.3 CRC32 over a Uint8Array (or ArrayBuffer).
 * @param {Uint8Array | ArrayBuffer} input
 * @returns {number} Unsigned 32-bit CRC32 integer
 */
export function crc32(input) {
  const bytes =
    input instanceof Uint8Array
      ? input
      : input instanceof ArrayBuffer
        ? new Uint8Array(input)
        : new Uint8Array(input || 0)

  let crc = 0xffffffff
  for (let i = 0; i < bytes.length; i++) {
    crc = CRC32_TABLE[(crc ^ bytes[i]) & 0xff] ^ (crc >>> 8)
  }
  return (crc ^ 0xffffffff) >>> 0
}

// Lookup table for standard Base64 decoding (-1 = invalid, -2 = whitespace)
const B64_LOOKUP = new Int8Array(128)
B64_LOOKUP.fill(-1)
const B64_ALPHABET =
  'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/'
for (let i = 0; i < B64_ALPHABET.length; i++) {
  B64_LOOKUP[B64_ALPHABET.charCodeAt(i)] = i
}
B64_LOOKUP[9] = -2 // \t
B64_LOOKUP[10] = -2 // \n
B64_LOOKUP[13] = -2 // \r
B64_LOOKUP[32] = -2 // space

/**
 * Lightweight pure-JS Base64 decoder for QuickJS / Vela environments
 * where `atob` and `Buffer` are unavailable.
 * @param {string} str
 * @returns {Uint8Array}
 */
export function base64ToBytes(str) {
  if (typeof str !== 'string') {
    throw new Error('Base64 input must be a string')
  }
  if (str.length === 0) {
    return new Uint8Array(0)
  }

  // Strip ASCII whitespace in a single scan and validate length
  const codes = []
  let padCount = 0
  for (let i = 0; i < str.length; i++) {
    const ch = str.charCodeAt(i)
    if (ch >= 128) {
      throw new Error('Invalid non-ASCII character in base64')
    }
    if (ch === 61) {
      // '=' padding
      padCount++
      if (padCount > 2) {
        throw new Error('Invalid base64 padding')
      }
      codes.push(-3)
      continue
    }
    const val = B64_LOOKUP[ch]
    if (val === -2) {
      continue
    }
    if (val === -1) {
      throw new Error('Invalid base64 character at index ' + i)
    }
    if (padCount > 0) {
      throw new Error('Unexpected base64 character after padding')
    }
    codes.push(val)
  }

  const len = codes.length
  if (len === 0) {
    return new Uint8Array(0)
  }
  if (len % 4 !== 0) {
    throw new Error('Invalid base64 length')
  }

  const outLen = (len / 4) * 3 - padCount
  const out = new Uint8Array(outLen)
  let outPos = 0

  for (let i = 0; i < len; i += 4) {
    const a = codes[i]
    const b = codes[i + 1]
    const c = codes[i + 2]
    const d = codes[i + 3]

    if (a < 0 || b < 0) {
      throw new Error('Invalid base64 quartet')
    }

    const triple =
      (a << 18) | (b << 12) | ((c >= 0 ? c : 0) << 6) | (d >= 0 ? d : 0)

    out[outPos++] = (triple >>> 16) & 0xff
    if (c >= 0 && outPos < outLen) {
      out[outPos++] = (triple >>> 8) & 0xff
    }
    if (d >= 0 && outPos < outLen) {
      out[outPos++] = triple & 0xff
    }
  }

  return out
}

/**
 * Reassembles chunked RideBand v1 map frames (`MAP_BEGIN` -> `MAP_CHUNK` -> `MAP_END`),
 * detects missing chunk indices for selective retransmission, verifies IEEE CRC32,
 * and enforces a strict 64 KB memory guard so Band 11 never OOMs.
 */
export class FrameAssembler {
  constructor(options = {}) {
    this.maxBytes =
      typeof options.maxBytes === 'number' && options.maxBytes > 0
        ? options.maxBytes
        : MAX_FRAME_BYTES
    this.active = null
  }

  reset() {
    this.active = null
  }

  /**
   * Handle `MAP_BEGIN` payload.
   */
  begin(payload) {
    if (!payload || typeof payload.fid !== 'number') {
      return { ok: false, fid: -1, err: 'invalid_begin' }
    }

    const fid = payload.fid
    const expectedBytes = Number(payload.bytes)
    const totalChunks = Number(payload.chunks)

    if (
      !Number.isInteger(totalChunks) ||
      totalChunks <= 0 ||
      !Number.isFinite(expectedBytes) ||
      expectedBytes < 0
    ) {
      this.active = null
      return { ok: false, fid, err: 'invalid_begin' }
    }

    if (expectedBytes > this.maxBytes) {
      this.active = null
      return { ok: false, fid, err: 'frame_too_large' }
    }

    this.active = {
      fid,
      fmt: payload.fmt || 'png',
      expectedBytes,
      totalChunks,
      w: Number(payload.w) || BAND_WIDTH,
      h: Number(payload.h) || BAND_HEIGHT,
      anchor: payload.anchor ? Object.assign({}, payload.anchor) : null,
      chunks: new Array(totalChunks).fill(null),
      receivedCount: 0,
      receivedBytes: 0
    }

    return { ok: true, fid }
  }

  /**
   * Handle `MAP_CHUNK` payload.
   */
  addChunk(payload) {
    if (!payload || !this.active || payload.fid !== this.active.fid) {
      return {
        ok: false,
        fid: payload ? payload.fid : -1,
        err: 'unknown_fid'
      }
    }

    const idx = payload.i
    if (!Number.isInteger(idx) || idx < 0 || idx >= this.active.totalChunks) {
      return { ok: false, fid: this.active.fid, err: 'invalid_chunk_index' }
    }

    if (
      typeof payload.n === 'number' &&
      payload.n !== this.active.totalChunks
    ) {
      return { ok: false, fid: this.active.fid, err: 'chunk_count_mismatch' }
    }

    let decoded
    try {
      decoded = base64ToBytes(payload.d)
    } catch (_err) {
      return { ok: false, fid: this.active.fid, err: 'invalid_base64' }
    }

    const existing = this.active.chunks[idx]
    const prevLen = existing ? existing.length : 0
    const nextTotalBytes = this.active.receivedBytes - prevLen + decoded.length

    if (nextTotalBytes > this.maxBytes) {
      const fid = this.active.fid
      this.active = null
      return { ok: false, fid, err: 'frame_too_large' }
    }

    if (!existing) {
      this.active.receivedCount++
    }
    this.active.chunks[idx] = decoded
    this.active.receivedBytes = nextTotalBytes

    return {
      ok: true,
      fid: this.active.fid,
      i: idx,
      receivedCount: this.active.receivedCount,
      totalChunks: this.active.totalChunks
    }
  }

  /**
   * Handle `MAP_END` payload.
   * Returns `{ ok, missing, err, bytes, anchor, fid, w, h, fmt }`.
   */
  finish(payload) {
    const fid = payload && typeof payload.fid === 'number' ? payload.fid : -1
    if (!this.active || this.active.fid !== fid) {
      return {
        ok: false,
        fid,
        missing: [],
        err: 'unknown_fid',
        bytes: null,
        anchor: null
      }
    }

    const missing = []
    for (let i = 0; i < this.active.totalChunks; i++) {
      if (this.active.chunks[i] === null) {
        missing.push(i)
      }
    }

    if (missing.length > 0) {
      // Keep active frame alive so sender can retransmit only missing chunks.
      return {
        ok: false,
        fid: this.active.fid,
        missing,
        err: 'missing_chunks',
        bytes: null,
        anchor: null
      }
    }

    const totalLen = this.active.receivedBytes
    if (totalLen > this.maxBytes) {
      this.active = null
      return {
        ok: false,
        fid,
        missing: [],
        err: 'frame_too_large',
        bytes: null,
        anchor: null
      }
    }

    const bytes = new Uint8Array(totalLen)
    let offset = 0
    for (let i = 0; i < this.active.totalChunks; i++) {
      const part = this.active.chunks[i]
      bytes.set(part, offset)
      offset += part.length
    }

    const expectedCrc = (Number(payload.crc) >>> 0)
    const actualCrc = crc32(bytes)
    if (actualCrc !== expectedCrc) {
      this.active = null
      return {
        ok: false,
        fid,
        missing: [],
        err: 'crc_mismatch',
        bytes: null,
        anchor: null,
        expectedCrc,
        actualCrc
      }
    }

    const completed = {
      ok: true,
      fid: this.active.fid,
      missing: [],
      err: null,
      bytes,
      anchor: this.active.anchor,
      w: this.active.w,
      h: this.active.h,
      fmt: this.active.fmt
    }
    this.active = null
    return completed
  }
}

/**
 * Project geographic coordinates (lat, lon, hdg) onto the cached map snapshot
 * pixel space using the exact tangent-plane + bearing rotation math from
 * RideBand v1 (`protocol-v1.md`).
 *
 * @param {{ lat: number, lon: number, mpp: number, bearing?: number, w?: number, h?: number }} anchor
 * @param {number} lat
 * @param {number} lon
 * @param {number} hdg
 * @returns {{ px: number, py: number, arrowDeg: number, inBounds: boolean }}
 */
export function projectGeoToPixel(anchor, lat, lon, hdg) {
  if (!anchor || typeof anchor.mpp !== 'number' || anchor.mpp <= 0) {
    return {
      px: BAND_WIDTH / 2,
      py: BAND_HEIGHT / 2,
      arrowDeg: 0,
      inBounds: false
    }
  }

  const w = typeof anchor.w === 'number' && anchor.w > 0 ? anchor.w : BAND_WIDTH
  const h = typeof anchor.h === 'number' && anchor.h > 0 ? anchor.h : BAND_HEIGHT
  const lat0 = anchor.lat
  const lon0 = anchor.lon
  const mpp = anchor.mpp
  const bearing = typeof anchor.bearing === 'number' ? anchor.bearing : 0

  // 1. Local tangent-plane offset in meters
  const dyNorth = (lat - lat0) * METERS_PER_DEG_LAT
  const dxEast =
    (lon - lon0) * METERS_PER_DEG_LAT * Math.cos((lat0 * Math.PI) / 180)

  // 2. Rotate by map bearing (clockwise from North, screen Y points down)
  const theta = (bearing * Math.PI) / 180
  const cosT = Math.cos(theta)
  const sinT = Math.sin(theta)
  const xMap = dxEast * cosT - dyNorth * sinT
  const yMap = -(dxEast * sinT + dyNorth * cosT)

  // 3. Meters to pixels relative to image center (w / 2, h / 2)
  const px = w / 2 + xMap / mpp
  const py = h / 2 + yMap / mpp

  // 4. Relative rider arrow angle on screen in [0, 360)
  const heading = typeof hdg === 'number' && !isNaN(hdg) ? hdg : 0
  const arrowDeg = (((heading - bearing) % 360) + 360) % 360

  const inBounds = px >= 0 && px <= w && py >= 0 && py <= h

  return { px, py, arrowDeg, inBounds }
}

/**
 * Construct a RideBand v1 JSON envelope (`HELLO_ACK`, `MAP_ACK`, `CMD`, `PONG`, etc.).
 * @param {string} type
 * @param {number} seq
 * @param {object} [payload]
 */
export function makeEnvelope(type, seq, payload = {}) {
  return {
    v: PROTOCOL_VERSION,
    t: type,
    seq,
    ts: Date.now(),
    p: payload
  }
}

/**
 * Safely parse an incoming RideBand v1 message (string or object).
 * Returns null if malformed or incompatible version.
 * @param {string | object} raw
 */
export function parseEnvelope(raw) {
  let obj = raw
  if (typeof raw === 'string') {
    try {
      obj = JSON.parse(raw)
    } catch (_err) {
      return null
    }
  }
  if (
    !obj ||
    typeof obj !== 'object' ||
    obj.v !== PROTOCOL_VERSION ||
    typeof obj.t !== 'string' ||
    !obj.p ||
    typeof obj.p !== 'object'
  ) {
    return null
  }
  return obj
}

/**
 * Format speed unit and optional live Bike ANT BMS + Fardriver telemetry pill
 * from a `POS` payload for the Band 11 HUD.
 *
 * @param {object} p
 * @returns {{
 *   speedUnit: string,
 *   hasBikeTelemetry: boolean,
 *   bmsText: string,
 *   bmsTextColor: string,
 *   bmsBgColor: string,
 *   bmsBorderColor: string
 * }}
 */
export function formatTelemetry(p) {
  const rawUnit =
    p && typeof p.unit === 'string' && p.unit.trim().length > 0
      ? p.unit.trim().toUpperCase()
      : 'MPH'
  const speedUnit = rawUnit === 'KM/H' || rawUnit === 'KMH' ? 'KM/H' : rawUnit

  const hasBikeTelemetry = Boolean(
    p &&
      p.bikeLinked === true &&
      typeof p.soc === 'number' &&
      !isNaN(p.soc) &&
      p.soc >= 0
  )

  if (!hasBikeTelemetry) {
    return {
      speedUnit,
      hasBikeTelemetry: false,
      bmsText: '',
      bmsTextColor: '#1FE0FA',
      bmsBgColor: 'rgba(31, 224, 250, 0.14)',
      bmsBorderColor: 'rgba(31, 224, 250, 0.72)'
    }
  }

  const soc = Math.round(Math.min(100, Math.max(0, p.soc)))
  const hasKw = typeof p.kw === 'number' && Number.isFinite(p.kw)
  const isRegen = hasKw && p.kw < -0.05

  let bmsText = soc + '%'
  if (hasKw) {
    if (isRegen) {
      bmsText += ' \u00b7 ' + Math.abs(p.kw).toFixed(1) + 'kW R'
    } else {
      bmsText += ' \u00b7 ' + Math.max(0, p.kw).toFixed(1) + 'kW'
    }
  } else if (typeof p.volts === 'number' && Number.isFinite(p.volts) && p.volts > 0) {
    bmsText += ' \u00b7 ' + p.volts.toFixed(1) + 'V'
  }

  let bmsTextColor = '#1FE0FA'
  let bmsBgColor = 'rgba(31, 224, 250, 0.14)'
  let bmsBorderColor = 'rgba(31, 224, 250, 0.72)'

  if (soc <= 15) {
    bmsTextColor = '#FF3D3D'
    bmsBgColor = 'rgba(255, 61, 61, 0.18)'
    bmsBorderColor = 'rgba(255, 61, 61, 0.85)'
  } else if (soc <= 30) {
    bmsTextColor = '#F5A623'
    bmsBgColor = 'rgba(245, 166, 35, 0.18)'
    bmsBorderColor = 'rgba(245, 166, 35, 0.85)'
  } else if (isRegen) {
    bmsTextColor = '#2EE59D'
    bmsBgColor = 'rgba(46, 229, 157, 0.18)'
    bmsBorderColor = 'rgba(46, 229, 157, 0.85)'
  }

  return {
    speedUnit,
    hasBikeTelemetry: true,
    bmsText,
    bmsTextColor,
    bmsBgColor,
    bmsBorderColor
  }
}
