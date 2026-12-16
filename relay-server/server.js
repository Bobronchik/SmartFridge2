"use strict";

const http = require("node:http");
const crypto = require("node:crypto");

const PORT = Number(process.env.PORT || 8080);
const CAMERA_ID = process.env.CAMERA_ID || "";
const CAMERA_TOKEN = process.env.CAMERA_TOKEN || "";
const APP_TOKEN = process.env.APP_TOKEN || "";
const MAX_FRAME_BYTES = 3 * 1024 * 1024;
const FRAME_STALE_MS = 30_000;

function failConfiguration() {
  const requiredSecrets = [["CAMERA_TOKEN", CAMERA_TOKEN], ["APP_TOKEN", APP_TOKEN]];
  const missing = requiredSecrets.filter(([, value]) => !value || value.length < 24);
  if (!CAMERA_ID) missing.push(["CAMERA_ID", CAMERA_ID]);
  if (missing.length) {
    console.error("Missing or too-short environment variables:", missing.map(([name]) => name).join(", "));
    process.exit(1);
  }
  if (!/^[A-Za-z0-9._-]{1,64}$/.test(CAMERA_ID)) {
    console.error("CAMERA_ID must use only letters, digits, dot, underscore or hyphen (max 64 chars).");
    process.exit(1);
  }
  if (CAMERA_TOKEN === APP_TOKEN) {
    console.error("CAMERA_TOKEN and APP_TOKEN must be different values.");
    process.exit(1);
  }
}
failConfiguration();

let latestFrame = null; // RAM only; never written to disk.
let latestFrameAt = 0;
let lastUploadAt = 0;

function send(res, status, contentType, body) {
  res.writeHead(status, {
    "Content-Type": contentType,
    "Cache-Control": "no-store, no-cache, must-revalidate, private",
    "Pragma": "no-cache",
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "no-referrer",
    "Content-Security-Policy": "default-src 'none'; frame-ancestors 'none'",
  });
  res.end(body);
}

function tokenMatches(req, expected) {
  const header = req.headers.authorization || "";
  const match = /^Bearer ([A-Za-z0-9._~-]{24,256})$/.exec(header);
  if (!match) return false;
  const supplied = Buffer.from(match[1], "utf8");
  const expectedBuffer = Buffer.from(expected, "utf8");
  return supplied.length === expectedBuffer.length && crypto.timingSafeEqual(supplied, expectedBuffer);
}

function readJpeg(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on("data", chunk => {
      total += chunk.length;
      if (total > MAX_FRAME_BYTES) {
        reject(Object.assign(new Error("Frame too large"), { status: 413 }));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => {
      const data = Buffer.concat(chunks);
      if (data.length < 4 || data[0] !== 0xff || data[1] !== 0xd8 || data[data.length - 2] !== 0xff || data[data.length - 1] !== 0xd9) {
        reject(Object.assign(new Error("Expected a complete JPEG image"), { status: 415 }));
        return;
      }
      resolve(data);
    });
    req.on("error", reject);
  });
}

const server = http.createServer(async (req, res) => {
  try {
    if (req.method === "GET" && req.url === "/health") {
      return send(res, 200, "application/json; charset=utf-8", JSON.stringify({ ok: true, service: "smartfridge-camera-relay" }));
    }

    const match = /^\/api\/camera\/([A-Za-z0-9._-]{1,64})\/(frame|status)$/.exec(req.url || "");
    if (!match || match[1] !== CAMERA_ID) {
      return send(res, 404, "application/json; charset=utf-8", JSON.stringify({ error: "camera_not_found" }));
    }
    const resource = match[2];

    if (req.method === "POST" && resource === "frame") {
      if (!tokenMatches(req, CAMERA_TOKEN)) {
        return send(res, 401, "application/json; charset=utf-8", JSON.stringify({ error: "unauthorized_camera" }));
      }
      if (!String(req.headers["content-type"] || "").toLowerCase().startsWith("image/jpeg")) {
        return send(res, 415, "application/json; charset=utf-8", JSON.stringify({ error: "jpeg_required" }));
      }
      const now = Date.now();
      if (now - lastUploadAt < 900) {
        return send(res, 429, "application/json; charset=utf-8", JSON.stringify({ error: "upload_rate_limited" }));
      }
      const frame = await readJpeg(req);
      latestFrame = frame;
      latestFrameAt = now;
      lastUploadAt = now;
      return send(res, 202, "application/json; charset=utf-8", JSON.stringify({ ok: true, received_at: latestFrameAt }));
    }

    if (req.method === "GET" && (resource === "frame" || resource === "status")) {
      if (!tokenMatches(req, APP_TOKEN)) {
        return send(res, 401, "application/json; charset=utf-8", JSON.stringify({ error: "unauthorized_app" }));
      }
      const online = Boolean(latestFrame && Date.now() - latestFrameAt <= FRAME_STALE_MS);
      if (resource === "status") {
        return send(res, 200, "application/json; charset=utf-8", JSON.stringify({
          camera_id: CAMERA_ID,
          online,
          last_frame_at: latestFrameAt || null,
        }));
      }
      if (!online) {
        return send(res, 503, "application/json; charset=utf-8", JSON.stringify({ error: "camera_offline" }));
      }
      res.writeHead(200, {
        "Content-Type": "image/jpeg",
        "Content-Length": latestFrame.length,
        "Cache-Control": "no-store, no-cache, must-revalidate, private",
        "Pragma": "no-cache",
        "X-Frame-Timestamp": String(latestFrameAt),
        "X-Content-Type-Options": "nosniff",
        "Referrer-Policy": "no-referrer",
      });
      return res.end(latestFrame);
    }

    return send(res, 405, "application/json; charset=utf-8", JSON.stringify({ error: "method_not_allowed" }));
  } catch (error) {
    if (!res.headersSent && !res.destroyed) {
      return send(res, error.status || 500, "application/json; charset=utf-8", JSON.stringify({ error: error.status ? error.message : "internal_error" }));
    }
    if (!res.destroyed) res.destroy();
  }
});

server.requestTimeout = 25_000;
server.headersTimeout = 10_000;
server.keepAliveTimeout = 5_000;
server.listen(PORT, "0.0.0.0", () => {
  console.log(`SmartFridge relay listening on ${PORT}; camera ID=${CAMERA_ID}`);
  console.log("Latest JPEG frames are held in memory only. TLS must be terminated by the hosting platform or reverse proxy.");
});
