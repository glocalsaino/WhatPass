// Points movement history for PassSource loyalty cards.
//
// The WhatPass operator scanner ("Validate pass") reports every points change it
// makes. Each report is checked against the PassSource pass editor with the
// template's edit code before it is stored, so only someone who knows the code can
// write history, and only for passes of the PassSource accounts listed in
// POINTS_ALLOWED_CLIENT_IDS. Firestore is closed to clients (see firestore.rules):
// only these functions read and write it.

const { onRequest } = require("firebase-functions/v2/https");
const { defineString } = require("firebase-functions/params");
const logger = require("firebase-functions/logger");
const admin = require("firebase-admin");
const crypto = require("crypto");

const REGION = "europe-southwest1";

// Comma-separated PassSource client ids whose movements are stored (set in .env).
const ALLOWED_CLIENT_IDS = defineString("POINTS_ALLOWED_CLIENT_IDS");
// PassSource hosts the scanner may talk to (the PassSource site and white-label domains).
const ALLOWED_HOSTS = defineString("POINTS_ALLOWED_HOSTS", { default: "www.passsource.com" });

const MAX_EXPORT_ROWS = 10000;

function allowedClientIds() {
  return ALLOWED_CLIENT_IDS.value().split(",").map((s) => s.trim()).filter(Boolean);
}

function allowedHosts() {
  return ALLOWED_HOSTS.value().split(",").map((s) => s.trim().toLowerCase()).filter(Boolean);
}

function codeHash(templateId, code) {
  return crypto.createHash("sha256").update(`${templateId}:${code}`).digest("hex");
}

function decodeEntities(s) {
  return s
    .replace(/&quot;/g, "\"")
    .replace(/&#0?39;|&apos;/g, "'")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&#(\d+);/g, (_, n) => String.fromCodePoint(Number(n)))
    .replace(/&amp;/g, "&");
}

function escapeRegExp(s) {
  return s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

/**
 * Loads the PassSource pass editor with the edit code. Returns
 * { clientId, values: { apiPath: value } } or null when the code is not accepted.
 */
async function loadEditor(host, hashedSerialNumber, templateId, editCode) {
  const url = new URL(`https://${host}/pass/editor.php`);
  url.searchParams.set("hashedSerialNumber", hashedSerialNumber);
  url.searchParams.set("templateId", templateId);
  url.searchParams.set("psEditCode", editCode);

  const response = await fetch(url, { redirect: "follow", signal: AbortSignal.timeout(15000) });
  const html = await response.text();
  if (!response.ok || !/name="psForm"/i.test(html)) return null;

  const clientId = (html.match(/[?&](?:amp;)?clientId=(\d+)/) || [])[1] || null;

  const values = {};
  const inputRe = /<input\b[^>]*>/gi;
  let m;
  while ((m = inputRe.exec(html))) {
    const tag = m[0];
    const name = (tag.match(/\bname="([^"]*)"/i) || [])[1];
    if (!name || !/^psForm_\d+_/.test(name)) continue;
    const value = (tag.match(/\bvalue="([^"]*)"/i) || [])[1] || "";
    values[name.replace(/^psForm_\d+_/, "")] = decodeEntities(value);
  }
  const areaRe = /<textarea\b[^>]*\bname="psForm_\d+_([^"]*)"[^>]*>([\s\S]*?)<\/textarea>/gi;
  while ((m = areaRe.exec(html))) values[m[1]] = decodeEntities(m[2]);

  return { clientId, values };
}

function toNumber(v) {
  if (v === null || v === undefined || v === "") return null;
  const n = Number(String(v).trim().replace(",", "."));
  return Number.isFinite(n) ? n : null;
}

function str(v, max = 200) {
  return typeof v === "string" ? v.slice(0, max) : "";
}

/**
 * POST /recordPointsMovement
 * Body (JSON): { host, hashedSerialNumber, templateId, editCode, fieldPath, fieldLabel,
 *                before, delta, after, source: "custom" | "template", deviceId, appVersion }
 * 201 stored · 400 bad request · 403 code rejected or account not enabled · 502 PassSource down
 */
exports.recordPointsMovement = onRequest({ region: REGION, cors: false }, async (req, res) => {
  if (req.method !== "POST") {
    res.status(405).send("Method Not Allowed");
    return;
  }
  const b = req.body || {};
  const host = str(b.host, 100).toLowerCase();
  const hashedSerialNumber = str(b.hashedSerialNumber);
  const templateId = str(b.templateId, 20);
  const editCode = str(b.editCode, 100);
  const fieldPath = str(b.fieldPath);
  const before = toNumber(b.before);
  const delta = toNumber(b.delta);
  const after = toNumber(b.after);

  if (!allowedHosts().includes(host) || !hashedSerialNumber || !/^\d+$/.test(templateId) ||
      !editCode || !/^[\w]+$/.test(fieldPath) || before === null || delta === null || after === null) {
    res.status(400).json({ success: false, error: "bad_request" });
    return;
  }
  // The balance can never be negative (the app does not allow it either)
  if (after < 0) {
    res.status(400).json({ success: false, error: "negative_balance" });
    return;
  }

  let editor;
  try {
    editor = await loadEditor(host, hashedSerialNumber, templateId, editCode);
  } catch (error) {
    logger.error("PassSource editor request failed", error);
    res.status(502).json({ success: false, error: "passsource_unavailable" });
    return;
  }
  if (!editor) {
    res.status(403).json({ success: false, error: "code_rejected" });
    return;
  }
  if (!editor.clientId || !allowedClientIds().includes(editor.clientId)) {
    res.status(403).json({ success: false, error: "account_not_enabled" });
    return;
  }

  const serverValue = editor.values[fieldPath];
  const db = admin.firestore();
  await db.collection("pointsMovements").add({
    clientId: editor.clientId,
    templateId,
    hashedSerialNumber,
    fieldPath,
    fieldLabel: str(b.fieldLabel, 100),
    before,
    delta,
    after,
    // What the pass holds now, to spot reports that do not match the card
    serverValue: serverValue === undefined ? null : serverValue,
    matchesCard: toNumber(serverValue) === after,
    source: b.source === "template" ? "template" : "custom",
    deviceId: str(b.deviceId, 64),
    appVersion: str(b.appVersion, 20),
    createdAt: admin.firestore.FieldValue.serverTimestamp(),
  });
  // Remember the verified code (hashed) so the export can check it without a pass
  await db.collection("pointsTemplates").doc(templateId).set({
    clientId: editor.clientId,
    host,
    codeHash: codeHash(templateId, editCode),
    lastMovementAt: admin.firestore.FieldValue.serverTimestamp(),
  }, { merge: true });

  res.status(201).json({ success: true });
});

function csvCell(v) {
  const s = v === null || v === undefined ? "" : String(v);
  return /[";\n\r]/.test(s) ? `"${s.replace(/"/g, "\"\"")}"` : s;
}

function decimal(n) {
  return n === null || n === undefined ? "" : String(n).replace(".", ",");
}

const dateFormat = new Intl.DateTimeFormat("es-ES", {
  timeZone: "Europe/Madrid",
  year: "numeric", month: "2-digit", day: "2-digit",
  hour: "2-digit", minute: "2-digit", second: "2-digit",
});

/**
 * GET /exportPointsMovements?templateId=…&code=…[&hashedSerialNumber=…]
 * Downloads the movements of a template (or of one card) as CSV for Excel
 * (";" separator, decimal comma, Europe/Madrid time). The code is the template's
 * edit code; it is checked against the one verified when movements were recorded.
 */
exports.exportPointsMovements = onRequest({ region: REGION, cors: false }, async (req, res) => {
  if (req.method !== "GET") {
    res.status(405).send("Method Not Allowed");
    return;
  }
  const templateId = str(req.query.templateId, 20);
  const code = str(req.query.code, 100);
  const hashedSerialNumber = str(req.query.hashedSerialNumber);
  if (!/^\d+$/.test(templateId) || !code) {
    res.status(400).send("templateId and code are required");
    return;
  }

  const db = admin.firestore();
  const template = await db.collection("pointsTemplates").doc(templateId).get();
  const expected = template.exists ? template.get("codeHash") : null;
  const given = codeHash(templateId, code);
  if (!expected || !crypto.timingSafeEqual(Buffer.from(expected), Buffer.from(given))) {
    res.status(403).send("Unknown template or wrong code");
    return;
  }

  let query = db.collection("pointsMovements").where("templateId", "==", templateId);
  if (hashedSerialNumber) query = query.where("hashedSerialNumber", "==", hashedSerialNumber);
  const snapshot = await query.limit(MAX_EXPORT_ROWS).get();

  const rows = snapshot.docs
    .map((d) => d.data())
    .sort((a, b) => (b.createdAt?.toMillis() ?? 0) - (a.createdAt?.toMillis() ?? 0));

  const header = ["Fecha", "Tarjeta", "Campo", "Antes", "Cantidad", "Después", "Origen", "Coincide con la tarjeta", "Dispositivo", "Versión app"];
  const lines = [header.join(";")];
  for (const r of rows) {
    lines.push([
      r.createdAt ? dateFormat.format(r.createdAt.toDate()).replace(", ", " ") : "",
      r.hashedSerialNumber,
      r.fieldLabel || r.fieldPath,
      decimal(r.before),
      decimal(r.delta),
      decimal(r.after),
      r.source === "template" ? "Plantilla" : "Operador",
      r.matchesCard ? "Sí" : "No",
      r.deviceId,
      r.appVersion,
    ].map(csvCell).join(";"));
  }

  const name = hashedSerialNumber ? `movimientos-${templateId}-tarjeta.csv` : `movimientos-${templateId}.csv`;
  res.set("Content-Type", "text/csv; charset=utf-8");
  res.set("Content-Disposition", `attachment; filename="${name}"`);
  res.set("Cache-Control", "no-store");
  // BOM so Excel opens it as UTF-8
  res.status(200).send("\uFEFF" + lines.join("\r\n") + "\r\n");
});
