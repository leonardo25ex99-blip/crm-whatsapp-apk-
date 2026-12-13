// Servidor del CRM WhatsApp (API oficial de WhatsApp Cloud de Meta)
// Usuarios con rol "admin" o "agent". Los admin ven y administran todo;
// cada agente solo ve y trabaja los contactos asignados a él.
// Los mensajes llegan por el webhook de Meta y se contestan desde la app.
//
// Variables de entorno:
//   WA_TOKEN            token permanente (usuario del sistema) de Meta
//   WA_PHONE_NUMBER_ID  identificador del número de teléfono en Meta
//   WA_VERIFY_TOKEN     palabra secreta que pones al configurar el webhook
//   WA_WABA_ID          (opcional) id de la cuenta de WhatsApp Business, para listar plantillas
//   WA_APP_SECRET       (opcional) secreto de la app de Meta, para validar la firma del webhook
//   DATA_DIR            carpeta donde se guarda la base de datos (en Railway: /data)

const express = require('express');
const { DatabaseSync } = require('node:sqlite');
const bcrypt = require('bcryptjs');
const jwt = require('jsonwebtoken');
const crypto = require('crypto');
const path = require('path');
const fs = require('fs');

const PORT = process.env.PORT || 3000;
const DATA_DIR = process.env.DATA_DIR || path.join(__dirname, 'data');
fs.mkdirSync(DATA_DIR, { recursive: true });

// Clave para firmar sesiones: variable de entorno o archivo persistente
let JWT_SECRET = process.env.JWT_SECRET;
if (!JWT_SECRET) {
  const f = path.join(DATA_DIR, 'secret.key');
  if (!fs.existsSync(f)) fs.writeFileSync(f, crypto.randomBytes(48).toString('hex'));
  JWT_SECRET = fs.readFileSync(f, 'utf8').trim();
}

// ---------------- Base de datos ----------------
const db = new DatabaseSync(path.join(DATA_DIR, 'crm.db'));
db.exec(`
PRAGMA journal_mode = WAL;
PRAGMA foreign_keys = ON;
CREATE TABLE IF NOT EXISTS users(
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL,
  username TEXT NOT NULL UNIQUE COLLATE NOCASE,
  password_hash TEXT NOT NULL,
  role TEXT NOT NULL CHECK(role IN ('admin','agent')),
  active INTEGER NOT NULL DEFAULT 1,
  created INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS stages(
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL, position INTEGER NOT NULL, color INTEGER NOT NULL, kind INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS contacts(
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL, phone TEXT NOT NULL, stage_id INTEGER NOT NULL,
  tags TEXT NOT NULL DEFAULT '', notes TEXT NOT NULL DEFAULT '', value REAL NOT NULL DEFAULT 0,
  followup INTEGER NOT NULL DEFAULT 0, owner_id INTEGER,
  created INTEGER NOT NULL, updated INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_contacts_owner ON contacts(owner_id);
CREATE TABLE IF NOT EXISTS templates(
  id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, body TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS logs(
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  contact_id INTEGER NOT NULL, user_id INTEGER, ts INTEGER NOT NULL, kind TEXT NOT NULL, text TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_logs_contact ON logs(contact_id);
CREATE TABLE IF NOT EXISTS messages(
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  contact_id INTEGER NOT NULL, dir TEXT NOT NULL, type TEXT NOT NULL DEFAULT 'text',
  text TEXT NOT NULL DEFAULT '', media_id TEXT NOT NULL DEFAULT '', mime TEXT NOT NULL DEFAULT '',
  wa_id TEXT, status TEXT NOT NULL DEFAULT '', error TEXT NOT NULL DEFAULT '',
  user_id INTEGER, ts INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_msg_contact ON messages(contact_id, id);
CREATE UNIQUE INDEX IF NOT EXISTS idx_msg_wa ON messages(wa_id) WHERE wa_id IS NOT NULL;
CREATE TABLE IF NOT EXISTS settings(key TEXT PRIMARY KEY, value TEXT NOT NULL);
`);
// Columnas nuevas de contactos (bases creadas con la versión anterior)
for (const col of [
  "unread INTEGER NOT NULL DEFAULT 0", "last_msg TEXT NOT NULL DEFAULT ''",
  "last_msg_at INTEGER NOT NULL DEFAULT 0", "last_in_at INTEGER NOT NULL DEFAULT 0",
]) { try { db.exec(`ALTER TABLE contacts ADD COLUMN ${col}`); } catch { /* ya existe */ } }

const getSetting = (k, def = '') => (db.prepare('SELECT value FROM settings WHERE key=?').get(k) || { value: def }).value;
const setSetting = (k, v) => db.prepare('INSERT INTO settings(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value').run(k, String(v));

const PALETTE = [0xFF2196F3, 0xFF8E24AA, 0xFFFB8C00, 0xFF00897B, 0xFF43A047, 0xFFE53935, 0xFF3949AB, 0xFFD81B60, 0xFF6D4C41, 0xFF546E7A]
  .map(c => c | 0); // enteros con signo, como los usa Android

if (db.prepare('SELECT COUNT(*) n FROM stages').get().n === 0) {
  const ins = db.prepare('INSERT INTO stages(name,position,color,kind) VALUES(?,?,?,?)');
  [['Nuevo', 0], ['Contactado', 0], ['Cotización', 0], ['Negociación', 0], ['Ganado', 1], ['Perdido', 2]]
    .forEach(([n, k], i) => ins.run(n, i, PALETTE[i], k));
}
if (db.prepare('SELECT COUNT(*) n FROM templates').get().n === 0) {
  const ins = db.prepare('INSERT INTO templates(title,body) VALUES(?,?)');
  [
    ['Saludo', '¡Hola {primer_nombre}! 👋 Gracias por escribirnos. ¿En qué te podemos ayudar?'],
    ['Cotización', 'Hola {primer_nombre}, te comparto la cotización que platicamos. Cualquier duda aquí estoy. 🙌'],
    ['Seguimiento', 'Hola {primer_nombre}, ¿cómo vas? Quería darle seguimiento a lo que platicamos. ¿Te puedo ayudar en algo más?'],
    ['Gracias', '¡Muchas gracias por tu preferencia, {primer_nombre}! Quedamos a tus órdenes. ✅'],
  ].forEach(([t, b]) => ins.run(t, b));
}

const now = () => Date.now();
const digits = s => String(s || '').replace(/\D/g, '');
const str = (v, max = 2000) => String(v ?? '').trim().slice(0, max);

function userOut(u) {
  return { id: u.id, name: u.name, username: u.username, role: u.role, active: !!u.active, created: u.created };
}
function contactOut(c) {
  return {
    id: c.id, name: c.name, phone: c.phone, stageId: c.stage_id, tags: c.tags, notes: c.notes,
    value: c.value, followup: c.followup, ownerId: c.owner_id || 0, ownerName: c.owner_name || '',
    created: c.created, updated: c.updated,
    unread: c.unread || 0, lastMsg: c.last_msg || '', lastMsgAt: c.last_msg_at || 0,
    lastInAt: c.last_in_at || 0, windowOpen: !!c.last_in_at && Date.now() - c.last_in_at < 24 * 3600_000,
  };
}
const CONTACT_SELECT = 'SELECT c.*, u.name AS owner_name FROM contacts c LEFT JOIN users u ON u.id = c.owner_id';

function inTx(fn) {
  db.exec('BEGIN');
  try { const r = fn(); db.exec('COMMIT'); return r; } catch (e) { db.exec('ROLLBACK'); throw e; }
}

// ---------------- App ----------------
const app = express();
app.disable('x-powered-by');
app.use(express.json({ limit: '5mb', verify: (req, res, buf) => { req.rawBody = buf; } }));

class HttpError extends Error { constructor(code, msg) { super(msg); this.code = code; } }
const fail = (code, msg) => { throw new HttpError(code, msg); };
const wrap = fn => (req, res, next) => { try { const r = fn(req, res); if (r !== undefined) res.json(r); } catch (e) { next(e); } };

function sign(u) { return jwt.sign({ uid: u.id }, JWT_SECRET, { expiresIn: '30d' }); }

function auth(req, res, next) {
  const h = req.headers.authorization || '';
  const tok = h.startsWith('Bearer ') ? h.slice(7) : '';
  try {
    const { uid } = jwt.verify(tok, JWT_SECRET);
    const u = db.prepare('SELECT * FROM users WHERE id=?').get(uid);
    if (!u || !u.active) return res.status(401).json({ error: 'Sesión no válida. Vuelve a entrar.' });
    req.user = u; next();
  } catch {
    res.status(401).json({ error: 'Sesión vencida. Vuelve a entrar.' });
  }
}
function admin(req, res, next) {
  if (req.user.role !== 'admin') return res.status(403).json({ error: 'Solo un administrador puede hacer esto.' });
  next();
}

// Límite simple de intentos de login por IP
const attempts = new Map();
function tooMany(ip) {
  const a = attempts.get(ip);
  if (!a) return false;
  if (now() - a.first > 15 * 60_000) { attempts.delete(ip); return false; }
  return a.count >= 10;
}
function failed(ip) {
  const a = attempts.get(ip);
  if (!a || now() - a.first > 15 * 60_000) attempts.set(ip, { first: now(), count: 1 }); else a.count++;
}

// ---------- Público ----------
app.get('/', (req, res) => res.type('text').send('CRM WhatsApp: servidor funcionando ✅'));

app.get('/api/status', wrap(() => ({
  ok: true, needsSetup: db.prepare('SELECT COUNT(*) n FROM users').get().n === 0,
})));

app.post('/api/setup', wrap(req => {
  if (db.prepare('SELECT COUNT(*) n FROM users').get().n > 0) fail(409, 'El servidor ya tiene administrador.');
  const name = str(req.body.name, 80), username = str(req.body.username, 40).toLowerCase(), pass = String(req.body.password || '');
  if (!name || !/^[a-z0-9._-]{3,40}$/.test(username)) fail(400, 'Usuario inválido (mínimo 3 letras o números, sin espacios).');
  if (pass.length < 6) fail(400, 'La contraseña debe tener al menos 6 caracteres.');
  const r = db.prepare('INSERT INTO users(name,username,password_hash,role,active,created) VALUES(?,?,?,?,1,?)')
    .run(name, username, bcrypt.hashSync(pass, 10), 'admin', now());
  const u = db.prepare('SELECT * FROM users WHERE id=?').get(r.lastInsertRowid);
  return { token: sign(u), user: userOut(u) };
}));

app.post('/api/login', wrap(req => {
  const ip = req.ip;
  if (tooMany(ip)) fail(429, 'Demasiados intentos. Espera 15 minutos.');
  const u = db.prepare('SELECT * FROM users WHERE username=?').get(str(req.body.username, 40).toLowerCase());
  if (!u || !bcrypt.compareSync(String(req.body.password || ''), u.password_hash)) {
    failed(ip); fail(401, 'Usuario o contraseña incorrectos.');
  }
  if (!u.active) fail(403, 'Tu usuario está desactivado. Habla con el administrador.');
  attempts.delete(ip);
  return { token: sign(u), user: userOut(u) };
}));

// ---------- Con sesión ----------
const api = express.Router();
api.use(auth);

api.get('/me', wrap(req => userOut(req.user)));

api.put('/me/password', wrap(req => {
  const cur = String(req.body.current || ''), nw = String(req.body.password || '');
  if (!bcrypt.compareSync(cur, req.user.password_hash)) fail(400, 'La contraseña actual no es correcta.');
  if (nw.length < 6) fail(400, 'La nueva contraseña debe tener al menos 6 caracteres.');
  db.prepare('UPDATE users SET password_hash=? WHERE id=?').run(bcrypt.hashSync(nw, 10), req.user.id);
  return { ok: true };
}));

// Usuarios (solo admin)
api.get('/users', admin, wrap(() => db.prepare('SELECT * FROM users ORDER BY role, name').all().map(userOut)));

api.post('/users', admin, wrap(req => {
  const name = str(req.body.name, 80), username = str(req.body.username, 40).toLowerCase();
  const pass = String(req.body.password || ''), role = req.body.role === 'admin' ? 'admin' : 'agent';
  if (!name) fail(400, 'Escribe el nombre.');
  if (!/^[a-z0-9._-]{3,40}$/.test(username)) fail(400, 'Usuario inválido (mínimo 3 letras o números, sin espacios).');
  if (pass.length < 6) fail(400, 'La contraseña debe tener al menos 6 caracteres.');
  if (db.prepare('SELECT id FROM users WHERE username=?').get(username)) fail(409, 'Ese usuario ya existe.');
  const r = db.prepare('INSERT INTO users(name,username,password_hash,role,active,created) VALUES(?,?,?,?,1,?)')
    .run(name, username, bcrypt.hashSync(pass, 10), role, now());
  return userOut(db.prepare('SELECT * FROM users WHERE id=?').get(r.lastInsertRowid));
}));

function adminsLeft(excludeId) {
  return db.prepare("SELECT COUNT(*) n FROM users WHERE role='admin' AND active=1 AND id<>?").get(excludeId).n;
}

api.put('/users/:id', admin, wrap(req => {
  const u = db.prepare('SELECT * FROM users WHERE id=?').get(Number(req.params.id));
  if (!u) fail(404, 'Usuario no encontrado.');
  const name = req.body.name !== undefined ? str(req.body.name, 80) : u.name;
  const username = req.body.username !== undefined ? str(req.body.username, 40).toLowerCase() : u.username;
  const role = req.body.role === undefined ? u.role : (req.body.role === 'admin' ? 'admin' : 'agent');
  const active = req.body.active === undefined ? u.active : (req.body.active ? 1 : 0);
  if (!name) fail(400, 'Escribe el nombre.');
  if (!/^[a-z0-9._-]{3,40}$/.test(username)) fail(400, 'Usuario inválido.');
  const other = db.prepare('SELECT id FROM users WHERE username=? AND id<>?').get(username, u.id);
  if (other) fail(409, 'Ese usuario ya existe.');
  if (u.role === 'admin' && (role !== 'admin' || !active) && adminsLeft(u.id) === 0)
    fail(400, 'Debe quedar al menos un administrador activo.');
  db.prepare('UPDATE users SET name=?, username=?, role=?, active=? WHERE id=?').run(name, username, role, active, u.id);
  if (req.body.password) {
    if (String(req.body.password).length < 6) fail(400, 'La contraseña debe tener al menos 6 caracteres.');
    db.prepare('UPDATE users SET password_hash=? WHERE id=?').run(bcrypt.hashSync(String(req.body.password), 10), u.id);
  }
  return userOut(db.prepare('SELECT * FROM users WHERE id=?').get(u.id));
}));

api.delete('/users/:id', admin, wrap(req => {
  const id = Number(req.params.id);
  if (id === req.user.id) fail(400, 'No puedes borrar tu propio usuario.');
  const u = db.prepare('SELECT * FROM users WHERE id=?').get(id);
  if (!u) fail(404, 'Usuario no encontrado.');
  if (u.role === 'admin' && adminsLeft(id) === 0) fail(400, 'Debe quedar al menos un administrador activo.');
  const moveTo = Number(req.query.moveTo) || req.user.id;
  inTx(() => {
    db.prepare('UPDATE contacts SET owner_id=? WHERE owner_id=?').run(moveTo, id);
    db.prepare('UPDATE logs SET user_id=NULL WHERE user_id=?').run(id);
    db.prepare('DELETE FROM users WHERE id=?').run(id);
  });
  return { ok: true };
}));

// Etapas
api.get('/stages', wrap(() => db.prepare('SELECT * FROM stages ORDER BY position, id').all()));

api.post('/stages', admin, wrap(req => {
  const name = str(req.body.name, 40);
  if (!name) fail(400, 'Escribe el nombre de la etapa.');
  const kind = [0, 1, 2].includes(Number(req.body.kind)) ? Number(req.body.kind) : 0;
  const count = db.prepare('SELECT COUNT(*) n, COALESCE(MAX(position),-1) m FROM stages').get();
  const r = db.prepare('INSERT INTO stages(name,position,color,kind) VALUES(?,?,?,?)')
    .run(name, count.m + 1, PALETTE[count.n % PALETTE.length], kind);
  return db.prepare('SELECT * FROM stages WHERE id=?').get(r.lastInsertRowid);
}));

api.put('/stages/:id', admin, wrap(req => {
  const s = db.prepare('SELECT * FROM stages WHERE id=?').get(Number(req.params.id));
  if (!s) fail(404, 'Etapa no encontrada.');
  const name = req.body.name !== undefined ? str(req.body.name, 40) : s.name;
  if (!name) fail(400, 'Escribe el nombre de la etapa.');
  const position = Number.isInteger(req.body.position) ? req.body.position : s.position;
  const kind = [0, 1, 2].includes(Number(req.body.kind)) ? Number(req.body.kind) : s.kind;
  const color = Number.isInteger(req.body.color) ? req.body.color : s.color;
  db.prepare('UPDATE stages SET name=?, position=?, kind=?, color=? WHERE id=?').run(name, position, kind, color, s.id);
  return db.prepare('SELECT * FROM stages WHERE id=?').get(s.id);
}));

api.delete('/stages/:id', admin, wrap(req => {
  const id = Number(req.params.id);
  const all = db.prepare('SELECT * FROM stages ORDER BY position').all();
  if (all.length <= 1) fail(400, 'Debe quedar al menos una etapa.');
  const target = Number(req.query.moveTo) || all.find(s => s.id !== id).id;
  inTx(() => {
    db.prepare('UPDATE contacts SET stage_id=? WHERE stage_id=?').run(target, id);
    db.prepare('DELETE FROM stages WHERE id=?').run(id);
  });
  return { ok: true };
}));

// Contactos
function getContact(id) { return db.prepare(CONTACT_SELECT + ' WHERE c.id=?').get(id); }
function visible(req, c) { return c && (req.user.role === 'admin' || c.owner_id === req.user.id); }
function duplicate(phone, exceptId) {
  const tail = digits(phone).slice(-10);
  if (tail.length < 8) return null;
  return db.prepare(CONTACT_SELECT).all().find(c => c.id !== exceptId && digits(c.phone).slice(-10) === tail) || null;
}
function validStage(id) {
  const s = db.prepare('SELECT id FROM stages WHERE id=?').get(Number(id));
  return s ? s.id : db.prepare('SELECT id FROM stages ORDER BY position LIMIT 1').get().id;
}
function validOwner(req, ownerId) {
  if (req.user.role !== 'admin') return req.user.id;
  const u = db.prepare('SELECT id FROM users WHERE id=?').get(Number(ownerId));
  return u ? u.id : req.user.id;
}

api.get('/contacts', wrap(req => {
  const rows = req.user.role === 'admin'
    ? db.prepare(CONTACT_SELECT + ' ORDER BY c.updated DESC').all()
    : db.prepare(CONTACT_SELECT + ' WHERE c.owner_id=? ORDER BY c.updated DESC').all(req.user.id);
  return rows.map(contactOut);
}));

api.post('/contacts', wrap(req => {
  const b = req.body;
  const name = str(b.name, 120), phone = str(b.phone, 40);
  if (!name) fail(400, 'Escribe un nombre.');
  if (digits(phone).length < 8) fail(400, 'Teléfono inválido.');
  const dup = duplicate(phone, 0);
  if (dup) fail(409, `Ese número ya está registrado: ${dup.name}` + (dup.owner_name ? ` (asignado a ${dup.owner_name})` : ''));
  const t = now();
  const r = db.prepare(`INSERT INTO contacts(name,phone,stage_id,tags,notes,value,followup,owner_id,created,updated)
    VALUES(?,?,?,?,?,?,?,?,?,?)`).run(
    name, phone, validStage(b.stageId), str(b.tags, 500), str(b.notes, 5000), Number(b.value) || 0,
    Number(b.followup) || 0, validOwner(req, b.ownerId), t, t);
  const id = Number(r.lastInsertRowid);
  db.prepare('INSERT INTO logs(contact_id,user_id,ts,kind,text) VALUES(?,?,?,?,?)').run(id, req.user.id, t, 'nota', str(b.logText, 200) || 'Contacto creado');
  return contactOut(getContact(id));
}));

api.put('/contacts/:id', wrap(req => {
  const c = getContact(Number(req.params.id));
  if (!visible(req, c)) fail(404, 'Contacto no encontrado.');
  const b = req.body;
  const name = b.name !== undefined ? str(b.name, 120) : c.name;
  const phone = b.phone !== undefined ? str(b.phone, 40) : c.phone;
  if (!name) fail(400, 'Escribe un nombre.');
  if (digits(phone).length < 8) fail(400, 'Teléfono inválido.');
  const dup = duplicate(phone, c.id);
  if (dup) fail(409, `Ese número ya está registrado: ${dup.name}` + (dup.owner_name ? ` (asignado a ${dup.owner_name})` : ''));
  const stageId = b.stageId !== undefined ? validStage(b.stageId) : c.stage_id;
  const ownerId = (b.ownerId !== undefined && req.user.role === 'admin') ? validOwner(req, b.ownerId) : c.owner_id;
  db.prepare(`UPDATE contacts SET name=?, phone=?, stage_id=?, tags=?, notes=?, value=?, followup=?, owner_id=?, updated=? WHERE id=?`).run(
    name, phone, stageId,
    b.tags !== undefined ? str(b.tags, 500) : c.tags,
    b.notes !== undefined ? str(b.notes, 5000) : c.notes,
    b.value !== undefined ? (Number(b.value) || 0) : c.value,
    b.followup !== undefined ? (Number(b.followup) || 0) : c.followup,
    ownerId, now(), c.id);
  const t = now();
  const logIns = db.prepare('INSERT INTO logs(contact_id,user_id,ts,kind,text) VALUES(?,?,?,?,?)');
  if (stageId !== c.stage_id) {
    const s = db.prepare('SELECT name FROM stages WHERE id=?').get(stageId);
    logIns.run(c.id, req.user.id, t, 'etapa', `Movido a ${s ? s.name : '?'}`);
  }
  if (ownerId !== c.owner_id) {
    const u = db.prepare('SELECT name FROM users WHERE id=?').get(ownerId);
    logIns.run(c.id, req.user.id, t, 'nota', `Asignado a ${u ? u.name : '?'}`);
  }
  return contactOut(getContact(c.id));
}));

api.delete('/contacts/:id', admin, wrap(req => {
  const id = Number(req.params.id);
  inTx(() => {
    db.prepare('DELETE FROM logs WHERE contact_id=?').run(id);
    db.prepare('DELETE FROM contacts WHERE id=?').run(id);
  });
  return { ok: true };
}));

// Historial
api.get('/contacts/:id/logs', wrap(req => {
  const c = getContact(Number(req.params.id));
  if (!visible(req, c)) fail(404, 'Contacto no encontrado.');
  return db.prepare(`SELECT l.id, l.contact_id AS contactId, l.ts, l.kind, l.text, COALESCE(u.name,'') AS userName
    FROM logs l LEFT JOIN users u ON u.id=l.user_id WHERE l.contact_id=? ORDER BY l.ts DESC LIMIT 300`).all(c.id);
}));

api.post('/contacts/:id/logs', wrap(req => {
  const c = getContact(Number(req.params.id));
  if (!visible(req, c)) fail(404, 'Contacto no encontrado.');
  const text = str(req.body.text, 2000);
  if (!text) fail(400, 'Escribe algo.');
  const t = now();
  db.prepare('INSERT INTO logs(contact_id,user_id,ts,kind,text) VALUES(?,?,?,?,?)').run(c.id, req.user.id, t, str(req.body.kind, 20) || 'nota', text);
  db.prepare('UPDATE contacts SET updated=? WHERE id=?').run(t, c.id);
  return { ok: true };
}));

api.delete('/logs/:id', admin, wrap(req => {
  db.prepare('DELETE FROM logs WHERE id=?').run(Number(req.params.id));
  return { ok: true };
}));

// Plantillas
api.get('/templates', wrap(() => db.prepare('SELECT * FROM templates ORDER BY title').all()));

api.post('/templates', admin, wrap(req => {
  const title = str(req.body.title, 60), body = str(req.body.body, 4000);
  if (!title || !body) fail(400, 'Faltan datos.');
  const r = db.prepare('INSERT INTO templates(title,body) VALUES(?,?)').run(title, body);
  return db.prepare('SELECT * FROM templates WHERE id=?').get(r.lastInsertRowid);
}));

api.put('/templates/:id', admin, wrap(req => {
  const title = str(req.body.title, 60), body = str(req.body.body, 4000);
  if (!title || !body) fail(400, 'Faltan datos.');
  db.prepare('UPDATE templates SET title=?, body=? WHERE id=?').run(title, body, Number(req.params.id));
  return db.prepare('SELECT * FROM templates WHERE id=?').get(Number(req.params.id));
}));

api.delete('/templates/:id', admin, wrap(req => {
  db.prepare('DELETE FROM templates WHERE id=?').run(Number(req.params.id));
  return { ok: true };
}));

// ================= WhatsApp Cloud API =================
const GRAPH = process.env.GRAPH_URL || 'https://graph.facebook.com/v21.0';
const WA_TOKEN = process.env.WA_TOKEN || '';
const WA_PHONE_ID = process.env.WA_PHONE_NUMBER_ID || '';
const WA_VERIFY = process.env.WA_VERIFY_TOKEN || '';
const WA_WABA = process.env.WA_WABA_ID || '';
const WA_SECRET = process.env.WA_APP_SECRET || '';
const waReady = () => !!(WA_TOKEN && WA_PHONE_ID);
const DEFAULT_CC = digits(process.env.DEFAULT_CC || '52');
// Número para WhatsApp: si viene a 10 dígitos se le pone la lada del país
function toWa(phone) {
  let d = digits(phone);
  if (d.startsWith('00')) d = d.slice(2);
  if (d.length === 10) d = DEFAULT_CC + d;
  return d;
}

async function graph(method, path, body) {
  if (!waReady()) throw new HttpError(400, 'WhatsApp no está configurado en el servidor (faltan WA_TOKEN y WA_PHONE_NUMBER_ID).');
  const r = await fetch(GRAPH + path, {
    method, headers: { Authorization: `Bearer ${WA_TOKEN}`, 'Content-Type': 'application/json' },
    body: body ? JSON.stringify(body) : undefined,
  });
  const j = await r.json().catch(() => ({}));
  if (!r.ok) {
    const e = j.error || {};
    let msg = e.error_data?.details || e.message || `Error de WhatsApp (${r.status})`;
    if (e.code === 131047 || /24 hours|re-engagement/i.test(msg))
      msg = 'Pasaron más de 24 horas desde el último mensaje del cliente. WhatsApp solo deja mandar una plantilla aprobada.';
    if (e.code === 190) msg = 'El token de WhatsApp venció o no es válido. Revisa WA_TOKEN en el servidor.';
    throw new HttpError(400, msg);
  }
  return j;
}

function pickOwner() {
  const users = db.prepare('SELECT * FROM users WHERE active=1 ORDER BY id').all();
  if (!users.length) return null;
  const firstAdmin = (users.find(u => u.role === 'admin') || users[0]).id;
  const pref = Number(getSetting('lead_owner', '0'));
  if (pref === -1) {
    const agents = users.filter(u => u.role === 'agent');
    if (!agents.length) return firstAdmin;
    const i = Number(getSetting('rr', '0'));
    setSetting('rr', i + 1);
    return agents[i % agents.length].id;
  }
  if (pref > 0 && users.some(u => u.id === pref)) return pref;
  return firstAdmin;
}

function contactForWa(waId, profileName) {
  const tail = digits(waId).slice(-10);
  let c = db.prepare('SELECT * FROM contacts').all().find(x => digits(x.phone).length >= 8 && digits(x.phone).slice(-10) === tail);
  if (c) {
    // Guarda el número completo de WhatsApp para poder contestar
    if (digits(c.phone) !== digits(waId)) db.prepare('UPDATE contacts SET phone=? WHERE id=?').run('+' + digits(waId), c.id);
    return c.id;
  }
  const t = now();
  const stage = db.prepare('SELECT id FROM stages ORDER BY position LIMIT 1').get();
  const r = db.prepare(`INSERT INTO contacts(name,phone,stage_id,tags,notes,value,followup,owner_id,created,updated)
    VALUES(?,?,?,?,?,?,?,?,?,?)`).run(profileName || ('+' + digits(waId)), '+' + digits(waId), stage.id, '', '', 0, 0, pickOwner(), t, t);
  const id = Number(r.lastInsertRowid);
  db.prepare('INSERT INTO logs(contact_id,user_id,ts,kind,text) VALUES(?,?,?,?,?)').run(id, null, t, 'nota', 'Nuevo chat desde WhatsApp');
  return id;
}

function describe(m) {
  switch (m.type) {
    case 'text': return { text: m.text?.body || '' };
    case 'image': return { text: m.image?.caption || '', media: m.image?.id, mime: m.image?.mime_type };
    case 'video': return { text: m.video?.caption || '', media: m.video?.id, mime: m.video?.mime_type };
    case 'audio': return { text: '', media: m.audio?.id, mime: m.audio?.mime_type };
    case 'document': return { text: m.document?.filename || m.document?.caption || '', media: m.document?.id, mime: m.document?.mime_type };
    case 'sticker': return { text: '', media: m.sticker?.id, mime: m.sticker?.mime_type };
    case 'location': return { text: `📍 ${m.location?.name || ''} https://maps.google.com/?q=${m.location?.latitude},${m.location?.longitude}`.trim() };
    case 'contacts': return { text: '👤 ' + (m.contacts || []).map(x => `${x.name?.formatted_name || ''} ${(x.phones || []).map(p => p.phone).join(', ')}`).join('; ') };
    case 'button': return { text: m.button?.text || '' };
    case 'interactive': return { text: m.interactive?.button_reply?.title || m.interactive?.list_reply?.title || '' };
    case 'reaction': return { text: `Reaccionó ${m.reaction?.emoji || ''}` };
    default: return { text: `[${m.type}]` };
  }
}
const PREVIEW = { image: '📷 Foto', video: '🎥 Video', audio: '🎤 Audio', document: '📄 Documento', sticker: '💟 Sticker' };

// Verificación del webhook (Meta la llama una vez al configurarlo)
app.get('/webhook', (req, res) => {
  if (req.query['hub.mode'] === 'subscribe' && WA_VERIFY && req.query['hub.verify_token'] === WA_VERIFY)
    return res.status(200).send(req.query['hub.challenge']);
  res.sendStatus(403);
});

// Mensajes y estados que manda Meta
app.post('/webhook', (req, res) => {
  if (WA_SECRET) {
    const sig = req.headers['x-hub-signature-256'] || '';
    const exp = 'sha256=' + crypto.createHmac('sha256', WA_SECRET).update(req.rawBody || '').digest('hex');
    if (sig.length !== exp.length || !crypto.timingSafeEqual(Buffer.from(sig), Buffer.from(exp))) return res.sendStatus(401);
  }
  res.sendStatus(200); // responder rápido; luego procesar
  try {
    for (const entry of req.body.entry || []) for (const ch of entry.changes || []) {
      const v = ch.value || {};
      const names = Object.fromEntries((v.contacts || []).map(c => [c.wa_id, c.profile?.name || '']));
      for (const m of v.messages || []) {
        if (db.prepare('SELECT id FROM messages WHERE wa_id=?').get(m.id)) continue;
        const cid = contactForWa(m.from, names[m.from]);
        const d = describe(m);
        const ts = (Number(m.timestamp) * 1000) || now();
        db.prepare(`INSERT INTO messages(contact_id,dir,type,text,media_id,mime,wa_id,status,ts) VALUES(?,?,?,?,?,?,?,?,?)`)
          .run(cid, 'in', m.type, d.text || '', d.media || '', d.mime || '', m.id, 'received', ts);
        const preview = (PREVIEW[m.type] ? PREVIEW[m.type] + (d.text ? ': ' + d.text : '') : d.text).slice(0, 300);
        db.prepare('UPDATE contacts SET unread=unread+1, last_msg=?, last_msg_at=?, last_in_at=?, updated=? WHERE id=?')
          .run(preview, ts, ts, now(), cid);
      }
      for (const st of v.statuses || []) {
        const err = (st.errors || [])[0];
        db.prepare('UPDATE messages SET status=?, error=? WHERE wa_id=?')
          .run(st.status, err ? (err.error_data?.details || err.title || err.message || '') : '', st.id);
      }
    }
  } catch (e) { console.error('webhook', e); }
});

function msgOut(m) {
  return {
    id: m.id, contactId: m.contact_id, dir: m.dir, type: m.type, text: m.text, mediaId: m.media_id, mime: m.mime,
    status: m.status, error: m.error, ts: m.ts, userName: m.user_name || '',
  };
}

function seeContact(req, id) {
  const c = getContact(Number(id));
  if (!visible(req, c)) fail(404, 'Contacto no encontrado.');
  return c;
}

api.get('/wa/status', wrap(() => ({ ready: waReady(), templates: !!WA_WABA })));

api.get('/contacts/:id/messages', wrap(req => {
  const c = seeContact(req, req.params.id);
  const after = Number(req.query.after) || 0;
  const rows = db.prepare(`SELECT m.*, u.name AS user_name FROM messages m LEFT JOIN users u ON u.id=m.user_id
    WHERE m.contact_id=? AND m.id>? ORDER BY m.id DESC LIMIT 300`).all(c.id, after).reverse();
  return rows.map(msgOut);
}));

api.post('/contacts/:id/read', wrap(req => {
  const c = seeContact(req, req.params.id);
  db.prepare('UPDATE contacts SET unread=0 WHERE id=?').run(c.id);
  // Palomitas azules en WhatsApp para el último mensaje recibido
  const last = db.prepare("SELECT wa_id FROM messages WHERE contact_id=? AND dir='in' ORDER BY id DESC LIMIT 1").get(c.id);
  if (last && waReady()) graph('POST', `/${WA_PHONE_ID}/messages`, { messaging_product: 'whatsapp', status: 'read', message_id: last.wa_id }).catch(() => {});
  return { ok: true };
}));

function saveOut(req, c, type, text, waId) {
  const t = now();
  const r = db.prepare(`INSERT INTO messages(contact_id,dir,type,text,wa_id,status,user_id,ts) VALUES(?,?,?,?,?,?,?,?)`)
    .run(c.id, 'out', type, text, waId || null, 'sent', req.user.id, t);
  db.prepare('UPDATE contacts SET unread=0, last_msg=?, last_msg_at=?, updated=? WHERE id=?').run(('Tú: ' + text).slice(0, 300), t, t, c.id);
  return msgOut({ ...db.prepare('SELECT * FROM messages WHERE id=?').get(r.lastInsertRowid), user_name: req.user.name });
}

api.post('/contacts/:id/messages', async (req, res, next) => {
  try {
    const c = seeContact(req, req.params.id);
    const text = str(req.body.text, 4096);
    if (!text) fail(400, 'Escribe un mensaje.');
    const to = toWa(c.phone);
    if (to.length < 8) fail(400, 'Este cliente no tiene número.');
    const j = await graph('POST', `/${WA_PHONE_ID}/messages`, {
      messaging_product: 'whatsapp', recipient_type: 'individual', to, type: 'text', text: { body: text, preview_url: true },
    });
    res.json(saveOut(req, c, 'text', text, j.messages?.[0]?.id));
  } catch (e) { next(e); }
});

// Plantillas aprobadas (para escribir fuera de la ventana de 24 h)
let tplCache = { at: 0, list: [] };
api.get('/wa/templates', async (req, res, next) => {
  try {
    if (!WA_WABA) fail(400, 'Falta WA_WABA_ID en el servidor para usar plantillas de WhatsApp.');
    if (Date.now() - tplCache.at > 5 * 60_000) {
      const j = await graph('GET', `/${WA_WABA}/message_templates?limit=200&fields=name,language,status,components`);
      tplCache = {
        at: Date.now(),
        list: (j.data || []).filter(t => t.status === 'APPROVED').map(t => {
          const body = (t.components || []).find(x => x.type === 'BODY')?.text || '';
          const params = (body.match(/\{\{\d+\}\}/g) || []).length;
          const headerParams = ((t.components || []).find(x => x.type === 'HEADER' && x.format === 'TEXT')?.text || '').match(/\{\{\d+\}\}/g)?.length || 0;
          return { name: t.name, language: t.language, body, params, usable: headerParams === 0 && !(t.components || []).some(x => x.type === 'HEADER' && x.format && x.format !== 'TEXT') };
        }),
      };
    }
    res.json(tplCache.list);
  } catch (e) { next(e); }
});

api.post('/contacts/:id/wa-template', async (req, res, next) => {
  try {
    const c = seeContact(req, req.params.id);
    const name = str(req.body.name, 512), language = str(req.body.language, 20) || 'es_MX';
    const params = Array.isArray(req.body.params) ? req.body.params.map(p => str(p, 1000)) : [];
    if (!name) fail(400, 'Elige una plantilla.');
    const to = toWa(c.phone);
    if (to.length < 8) fail(400, 'Este cliente no tiene número.');
    const template = { name, language: { code: language } };
    if (params.length) template.components = [{ type: 'body', parameters: params.map(t => ({ type: 'text', text: t })) }];
    const j = await graph('POST', `/${WA_PHONE_ID}/messages`, { messaging_product: 'whatsapp', to, type: 'template', template });
    let shown = str(req.body.body, 4096) || name;
    params.forEach((p, i) => { shown = shown.split(`{{${i + 1}}}`).join(p); });
    res.json(saveOut(req, c, 'template', shown, j.messages?.[0]?.id));
  } catch (e) { next(e); }
});

// Fotos, audios y documentos recibidos (el servidor los descarga de Meta)
api.get('/media/:mediaId', async (req, res, next) => {
  try {
    const m = db.prepare('SELECT * FROM messages WHERE media_id=?').get(String(req.params.mediaId));
    if (!m) fail(404, 'No encontrado.');
    seeContact(req, m.contact_id);
    const info = await graph('GET', `/${encodeURIComponent(m.media_id)}`);
    const r = await fetch(info.url, { headers: { Authorization: `Bearer ${WA_TOKEN}` } });
    if (!r.ok) fail(400, 'Meta ya no tiene ese archivo (se borran a los 30 días).');
    res.set('Content-Type', info.mime_type || m.mime || 'application/octet-stream');
    res.send(Buffer.from(await r.arrayBuffer()));
  } catch (e) { next(e); }
});

// Asignación de chats nuevos (solo admin)
api.get('/settings', admin, wrap(() => ({ leadOwner: Number(getSetting('lead_owner', '0')) })));
api.put('/settings', admin, wrap(req => {
  if (req.body.leadOwner !== undefined) setSetting('lead_owner', Number(req.body.leadOwner) || 0);
  return { leadOwner: Number(getSetting('lead_owner', '0')) };
}));

app.use('/api', api);

app.use((req, res) => res.status(404).json({ error: 'No encontrado' }));
// eslint-disable-next-line no-unused-vars
app.use((err, req, res, next) => {
  if (err instanceof HttpError) return res.status(err.code).json({ error: err.message });
  if (err.type === 'entity.parse.failed') return res.status(400).json({ error: 'Datos inválidos' });
  console.error(err);
  res.status(500).json({ error: 'Error interno del servidor' });
});

// ================= Respaldos automáticos =================
// Si BACKUP_DIR está definido (por ejemplo una carpeta de OneDrive), cada BACKUP_HOURS
// se guarda una copia completa y segura de la base de datos. Se conservan las últimas BACKUP_KEEP.
const BACKUP_DIR = process.env.BACKUP_DIR || '';
const BACKUP_HOURS = Math.max(0.25, Number(process.env.BACKUP_HOURS) || 1);
const BACKUP_KEEP = Math.max(3, Number(process.env.BACKUP_KEEP) || 72);
function backup() {
  if (!BACKUP_DIR) return;
  try {
    fs.mkdirSync(BACKUP_DIR, { recursive: true });
    const d = new Date(), z = n => String(n).padStart(2, '0');
    const name = `crm-${d.getFullYear()}${z(d.getMonth() + 1)}${z(d.getDate())}-${z(d.getHours())}${z(d.getMinutes())}.db`;
    const tmp = path.join(DATA_DIR, 'respaldo-tmp.db');
    try { fs.unlinkSync(tmp); } catch { }
    db.exec(`VACUUM INTO '${tmp.replace(/'/g, "''")}'`);     // copia consistente aunque el servidor esté trabajando
    fs.copyFileSync(tmp, path.join(BACKUP_DIR, name));
    fs.unlinkSync(tmp);
    const old = fs.readdirSync(BACKUP_DIR).filter(f => /^crm-\d{8}-\d{4}\.db$/.test(f)).sort();
    old.slice(0, Math.max(0, old.length - BACKUP_KEEP)).forEach(f => fs.unlinkSync(path.join(BACKUP_DIR, f)));
    console.log(`Respaldo guardado: ${name}`);
  } catch (e) { console.error('Error al respaldar:', e.message); }
}
if (BACKUP_DIR) {
  setTimeout(backup, 60_000);
  setInterval(backup, BACKUP_HOURS * 3600_000);
}

app.listen(PORT, () => console.log(`CRM WhatsApp escuchando en el puerto ${PORT} (datos en ${DATA_DIR}) · WhatsApp ${waReady() ? 'configurado ✅' : 'SIN configurar'}`));
