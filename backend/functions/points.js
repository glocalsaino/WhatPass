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

// Named entities the PassSource editor uses (PHP htmlentities: the HTML 4 set, minus Greek)
const LATIN1_NAMES = ("nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy reg macr " +
  "deg plusmn sup2 sup3 acute micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest " +
  "Agrave Aacute Acirc Atilde Auml Aring AElig Ccedil Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml " +
  "ETH Ntilde Ograve Oacute Ocirc Otilde Ouml times Oslash Ugrave Uacute Ucirc Uuml Yacute THORN szlig " +
  "agrave aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml igrave iacute icirc iuml " +
  "eth ntilde ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc uuml yacute thorn yuml").split(" ");

const NAMED_ENTITIES = Object.assign(
  Object.fromEntries(LATIN1_NAMES.map((name, i) => [name, 160 + i])),
  {
    amp: 38, lt: 60, gt: 62, quot: 34, apos: 39,
    OElig: 338, oelig: 339, Scaron: 352, scaron: 353, Yuml: 376, fnof: 402, circ: 710, tilde: 732,
    ensp: 8194, emsp: 8195, thinsp: 8201, zwnj: 8204, zwj: 8205, lrm: 8206, rlm: 8207,
    ndash: 8211, mdash: 8212, lsquo: 8216, rsquo: 8217, sbquo: 8218, ldquo: 8220, rdquo: 8221,
    bdquo: 8222, dagger: 8224, Dagger: 8225, bull: 8226, hellip: 8230, permil: 8240, prime: 8242,
    Prime: 8243, lsaquo: 8249, rsaquo: 8250, oline: 8254, frasl: 8260, euro: 8364, trade: 8482,
    larr: 8592, uarr: 8593, rarr: 8594, darr: 8595, harr: 8596, crarr: 8629, lArr: 8656,
    uArr: 8657, rArr: 8658, dArr: 8659, hArr: 8660, minus: 8722, ne: 8800, le: 8804, ge: 8805,
    infin: 8734, loz: 9674, spades: 9824, clubs: 9827, hearts: 9829, diams: 9830,
  },
);

// Decodes HTML character references in one pass ("&amp;rarr;" stays "&rarr;")
function decodeEntities(s) {
  return s.replace(/&(#[xX][0-9a-fA-F]+|#\d+|[A-Za-z][A-Za-z0-9]*);/g, (match, e) => {
    let code;
    if (e[0] === "#") code = e[1] === "x" || e[1] === "X" ? parseInt(e.slice(2), 16) : parseInt(e.slice(1), 10);
    else code = NAMED_ENTITIES[e];
    return Number.isInteger(code) && code >= 0 && code <= 0x10ffff ? String.fromCodePoint(code) : match;
  });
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

// Card field (key CLIENTE or CUSTOMER) with the customer name the operator fills in
function customerName(values) {
  const key = Object.keys(values).find((k) => /^structure_\w*Fields_(CLIENTE|CUSTOMER)_value$/i.test(k));
  const name = key ? values[key].trim() : "";
  return name || null;
}

function cardDocId(templateId, hashedSerialNumber) {
  return crypto.createHash("sha256").update(`${templateId}:${hashedSerialNumber}`).digest("hex");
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
  // Read from the card itself, so the history always shows what the card says
  const customer = customerName(editor.values);
  const db = admin.firestore();
  await db.collection("pointsMovements").add({
    clientId: editor.clientId,
    templateId,
    hashedSerialNumber,
    fieldPath,
    fieldLabel: str(b.fieldLabel, 100),
    customerName: customer,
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
  // Latest customer name of each card, used by the export for all its movements
  await db.collection("pointsCards").doc(cardDocId(templateId, hashedSerialNumber)).set({
    templateId,
    hashedSerialNumber,
    customerName: customer,
    lastMovementAt: admin.firestore.FieldValue.serverTimestamp(),
  }, { merge: true });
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

  const cards = await db.collection("pointsCards").where("templateId", "==", templateId).get();
  const latestName = new Map(cards.docs.map((d) => [d.get("hashedSerialNumber"), d.get("customerName")]));

  const rows = snapshot.docs
    .map((d) => d.data())
    .sort((a, b) => (b.createdAt?.toMillis() ?? 0) - (a.createdAt?.toMillis() ?? 0));

  const header = ["Fecha", "Cliente", "Tarjeta", "Campo", "Antes", "Cantidad", "Después", "Origen", "Coincide con la tarjeta", "Dispositivo", "Versión app"];
  const lines = [header.join(";")];
  for (const r of rows) {
    lines.push([
      r.createdAt ? dateFormat.format(r.createdAt.toDate()).replace(", ", " ") : "",
      latestName.get(r.hashedSerialNumber) || r.customerName || "",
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
