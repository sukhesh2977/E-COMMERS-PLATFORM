'use strict';
// SOLASTA backend: Node >= 22.13, zero npm dependencies (built-in node:sqlite).
const http = require('http'), fs = require('fs'), path = require('path'), crypto = require('crypto');
const { DatabaseSync } = require('node:sqlite');

const PORT = process.env.PORT || 3000;
const ADMIN_EMAIL = (process.env.ADMIN_EMAIL || 'admin@solasta.io').toLowerCase();
const ADMIN_PASSWORD = process.env.ADMIN_PASSWORD || 'SOLASTA_ADMIN_2026';
const PUBLIC = fs.existsSync(path.join(__dirname, 'public')) ? path.join(__dirname, 'public') : __dirname;
const SEED_FILE = path.join(__dirname, 'seed-products.json');

fs.mkdirSync(path.join(__dirname, 'data'), { recursive: true });
fs.mkdirSync(path.join(__dirname, 'public'), { recursive: true });

const db = new DatabaseSync(process.env.DB_FILE || path.join(__dirname, 'data', 'solasta.db'));
db.exec(`PRAGMA journal_mode=WAL;
CREATE TABLE IF NOT EXISTS products(id INTEGER PRIMARY KEY AUTOINCREMENT,title TEXT NOT NULL,price REAL NOT NULL CHECK(price>=0),tag TEXT,stock INTEGER NOT NULL DEFAULT 0 CHECK(stock>=0),image TEXT,descr TEXT);
CREATE TABLE IF NOT EXISTS users(id TEXT PRIMARY KEY,name TEXT,email TEXT UNIQUE COLLATE NOCASE,salt TEXT,hash TEXT,joined TEXT);
CREATE TABLE IF NOT EXISTS orders(id TEXT PRIMARY KEY,customer TEXT,email TEXT COLLATE NOCASE,address TEXT,items TEXT,items_json TEXT,total REAL,payment TEXT,status TEXT DEFAULT 'Pending',date TEXT,created_at TEXT);
CREATE TABLE IF NOT EXISTS subscribers(email TEXT PRIMARY KEY COLLATE NOCASE,date TEXT);
CREATE TABLE IF NOT EXISTS messages(id TEXT PRIMARY KEY,name TEXT,email TEXT,subject TEXT,message TEXT,date TEXT,status TEXT DEFAULT 'Unread');
CREATE TABLE IF NOT EXISTS settings(k TEXT PRIMARY KEY,v TEXT);`);

const all = (s, ...p) => db.prepare(s).all(...p);
const one = (s, ...p) => db.prepare(s).get(...p);
const run = (s, ...p) => db.prepare(s).run(...p);
const PCOLS = `id,title,price,tag,stock,image,descr AS "desc"`;
const today = () => new Date().toISOString().slice(0, 10);
const E = (code, msg) => Object.assign(new Error(msg), { code, statusCode: code });
const esc = s => String(s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const str = (v, max = 200) => esc(String(v ?? '').trim().slice(0, max)); // escaped on input: UI renders via innerHTML
const mail = v => { v = String(v ?? '').trim().toLowerCase().slice(0, 150); return /^[^\s@<>"']+@[^\s@<>"']+\.[^\s@<>"']+$/.test(v) ? v : null; };
const DEFAULT_IMG = 'https://images.unsplash.com/photo-1556905055-8f358a7a47b2?auto=format&fit=crop&w=600&q=80';
const img = v => /^https?:\/\/[^\s"'<>]+$/i.test(String(v || '').trim()) ? String(v).trim().slice(0, 600) : DEFAULT_IMG;

function seed() {
  if (!fs.existsSync(SEED_FILE)) return;
  const items = JSON.parse(fs.readFileSync(SEED_FILE, 'utf8'));
  for (const p of items) {
    const title = p.title || p.name;
    const price = Number(p.price) || 0;
    const tag = p.tag || p.category || 'Best Seller';
    const stock = p.stock !== undefined ? Number(p.stock) : 10;
    const image = p.image || DEFAULT_IMG;
    const desc = p.desc || p.description || '';
    run('INSERT INTO products(id,title,price,tag,stock,image,descr) VALUES(?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET title=excluded.title, price=excluded.price, tag=excluded.tag, stock=excluded.stock, image=excluded.image, descr=excluded.descr',
      p.id, title, price, tag, stock, image, desc);
  }
}
if (!one('SELECT COUNT(*) c FROM products').c) seed();
if (!one("SELECT v FROM settings WHERE k='secret'")) run("INSERT INTO settings VALUES('secret',?)", crypto.randomBytes(32).toString('hex'));
const SECRET = process.env.TOKEN_SECRET || one("SELECT v FROM settings WHERE k='secret'").v;

// ---- auth ----
const b64 = b => Buffer.from(b).toString('base64url');
const sign = u => { const p = b64(JSON.stringify({ ...u, exp: Date.now() + 12 * 3600e3 })); return p + '.' + crypto.createHmac('sha256', SECRET).update(p).digest('base64url'); };
function verify(tok) {
  const [p, s] = String(tok || '').split('.');
  if (!p || !s) return null;
  const good = crypto.createHmac('sha256', SECRET).update(p).digest('base64url');
  if (s.length !== good.length || !crypto.timingSafeEqual(Buffer.from(s), Buffer.from(good))) return null;
  const u = JSON.parse(Buffer.from(p, 'base64url').toString());
  return u.exp > Date.now() ? u : null;
}
const hashPw = (pw, salt) => crypto.scryptSync(pw, salt, 64).toString('hex');
const sameStr = (a, b) => { const x = crypto.createHash('sha256').update(a).digest(), y = crypto.createHash('sha256').update(b).digest(); return crypto.timingSafeEqual(x, y); };
const tries = new Map();
function throttle(ip, ok) {
  const t = tries.get(ip) || { n: 0, at: Date.now() };
  if (Date.now() - t.at > 15 * 60e3) { t.n = 0; t.at = Date.now(); }
  if (t.n >= 10) throw E(429, 'TOO MANY ATTEMPTS — TRY LATER');
  if (!ok) { t.n++; tries.set(ip, t); } else tries.delete(ip);
}

// ---- order creation (server-side pricing, stock check, atomic) ----
function createOrder(b) {
  const name = str(b.name, 100), email = mail(b.email), address = str(b.address, 300), payment = str(b.payment, 40) || 'Card';
  if (!name || !email || address.length < 5) throw E(400, 'INVALID RECIPIENT DETAILS');
  if (!Array.isArray(b.items) || !b.items.length || b.items.length > 50) throw E(400, 'BAG IS EMPTY');
  db.exec('BEGIN IMMEDIATE');
  try {
    let sub = 0, qty = 0; const lines = [];
    for (const it of b.items) {
      const n = Math.floor(Number(it.qty)), p = one('SELECT * FROM products WHERE id=?', Number(it.id));
      if (!p || !(n > 0) || n > 99) throw E(400, 'INVALID ITEM IN BAG');
      if (p.stock < n) throw E(409, `INSUFFICIENT STOCK: ${p.title} (${p.stock} LEFT)`);
      run('UPDATE products SET stock=stock-? WHERE id=?', n, p.id);
      sub += p.price * n; qty += n;
      lines.push({ id: p.id, title: p.title, size: ['S', 'M', 'L', 'XL'].includes(it.size) ? it.size : 'M', qty: n, price: p.price });
    }
    const total = Math.round((sub - (qty >= 2 || b.promo === true ? sub * 0.15 : 0)) * 100) / 100;
    const id = 'ORD-' + crypto.randomBytes(3).toString('hex').toUpperCase();
    const items = lines.map(l => `${l.qty}x ${l.title} (${l.size})`).join(', ');
    run('INSERT INTO orders VALUES(?,?,?,?,?,?,?,?,?,?,?)', id, `${name} (${email})`, email, address, items, JSON.stringify(lines), total, payment, 'Pending', today(), new Date().toISOString());
    db.exec('COMMIT');
    return { id, total, lines, items, address, payment, customer: name, email, status: 'Pending', date: new Date().toISOString() };
  } catch (e) { db.exec('ROLLBACK'); throw e; }
}

function addProduct(b) {
  const title = str(b.title || b.name, 120), price = Number(b.price);
  if (!title || !(price >= 0)) throw E(400, 'TITLE AND VALID PRICE REQUIRED');
  const stock = Math.max(0, parseInt(b.stock, 10) || 0);
  const r = run('INSERT INTO products(title,price,tag,stock,image,descr) VALUES(?,?,?,?,?,?)', title, Math.round(price * 100) / 100, str(b.tag || b.category, 40) || 'Best Seller', stock, img(b.image), str(b.desc || b.description, 600) || 'New season archival release item.');
  return one(`SELECT ${PCOLS} FROM products WHERE id=?`, Number(r.lastInsertRowid));
}

// ---- routes: [method, regex, admin?, handler(ctx)] ----
const R = [];
const route = (m, re, admin, fn) => R.push([m, re, admin, fn]);
const sess = (u, role) => ({ token: sign({ role, name: u.name, email: u.email }), user: { role, name: u.name, email: u.email } });

// Feature 1: Fresh GET /api/products reading directly from seed-products.json
route('GET', /^\/api\/products$/, false, async () => {
  try {
    const raw = await fs.promises.readFile(SEED_FILE, 'utf8');
    const items = JSON.parse(raw);
    return items.map(p => ({
      id: p.id,
      title: p.title || p.name || 'Untitled',
      name: p.name || p.title || 'Untitled',
      price: Number(p.price) || 0,
      tag: p.tag || p.category || 'Best Seller',
      category: p.category || p.tag || 'Best Seller',
      stock: p.stock !== undefined ? Number(p.stock) : 10,
      image: p.image || DEFAULT_IMG,
      desc: p.desc || p.description || '',
      description: p.description || p.desc || ''
    }));
  } catch {
    return all(`SELECT ${PCOLS} FROM products ORDER BY id`);
  }
});

// Feature 1: Dynamic Product Adder POST /api/products
route('POST', /^\/api\/products$/, false, async ({ b }) => {
  const title = str(b.title || b.name, 120);
  const price = Number(b.price);
  if (!title) throw E(400, 'PRODUCT TITLE / NAME IS REQUIRED');
  if (isNaN(price) || price < 0) throw E(400, 'VALID NON-NEGATIVE PRICE REQUIRED');

  const tag = str(b.tag || b.category, 50) || 'New Arrival';
  const desc = str(b.desc || b.description, 600) || 'New season archival release item.';
  const stock = b.stock !== undefined && b.stock !== '' ? Math.max(0, parseInt(b.stock, 10) || 0) : 15;
  const image = img(b.image);

  let items = [];
  try {
    const raw = await fs.promises.readFile(SEED_FILE, 'utf8');
    items = JSON.parse(raw);
    if (!Array.isArray(items)) items = [];
  } catch {
    items = [];
  }

  // Auto-generate a unique ID
  const maxId = items.reduce((max, p) => Math.max(max, Number(p.id) || 0), 0);
  const newId = maxId + 1;

  const newProduct = {
    id: newId,
    title,
    name: title,
    price: Math.round(price * 100) / 100,
    tag,
    category: tag,
    stock,
    image,
    desc,
    description: desc
  };

  items.push(newProduct);

  // Write using fs.promises so changes persist across server restarts
  await fs.promises.writeFile(SEED_FILE, JSON.stringify(items, null, 2), 'utf8');

  // Sync to SQLite so bag checkout and database queries find the product
  try {
    run('INSERT INTO products(id,title,price,tag,stock,image,descr) VALUES(?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET title=excluded.title, price=excluded.price, tag=excluded.tag, stock=excluded.stock, image=excluded.image, descr=excluded.descr',
      newProduct.id, newProduct.title, newProduct.price, newProduct.tag, newProduct.stock, newProduct.image, newProduct.desc);
  } catch (dbErr) {
    console.warn('SQLite product sync note:', dbErr.message);
  }

  // Return HTTP 201 with created product object
  return { __status: 201, ...newProduct };
});

// Feature 2: "Vibe-to-Cart" Smart Bundle Builder
route('POST', /^\/api\/smart-bundle$/, false, async ({ b }) => {
  const prompt = String(b.prompt || b.query || b.vibe || '').trim();
  let maxBudget = b.maxBudget !== undefined && b.maxBudget !== '' ? Number(b.maxBudget) : null;

  // Extract budget from prompt if not explicitly provided
  if (!maxBudget || isNaN(maxBudget) || maxBudget <= 0) {
    const budgetMatch = prompt.match(/(?:under|below|budget|within|max|less than|around|\<|₹|\$)\s*₹?\s*(\d+(?:\.\d+)?)/i) ||
                        prompt.match(/(\d+(?:\.\d+)?)\s*(?:rs|inr|₹|\$)/i);
    if (budgetMatch) {
      maxBudget = parseFloat(budgetMatch[1]);
    }
  }

  // Read fresh products from seed-products.json (including newly added items)
  let products = [];
  try {
    const raw = await fs.promises.readFile(SEED_FILE, 'utf8');
    products = JSON.parse(raw).map(p => ({
      id: p.id,
      title: p.title || p.name || 'Untitled',
      name: p.name || p.title || 'Untitled',
      price: Number(p.price) || 0,
      tag: p.tag || p.category || 'Streetwear',
      category: p.category || p.tag || 'Streetwear',
      stock: p.stock !== undefined ? Number(p.stock) : 10,
      image: p.image || DEFAULT_IMG,
      desc: p.desc || p.description || '',
      description: p.description || p.desc || ''
    }));
  } catch (err) {
    throw E(500, 'FAILED TO READ PRODUCT CATALOG');
  }

  if (!products.length) {
    throw E(404, 'NO PRODUCTS AVAILABLE FOR BUNDLING');
  }

  // Natural language token parsing
  const cleanPrompt = prompt.toLowerCase().replace(/[^a-z0-9\s₹]/g, ' ');
  const stopWords = new Set(['a', 'an', 'the', 'for', 'with', 'and', 'under', 'in', 'to', 'my', 'me', 'of', 'get', 'look', 'kit', 'vibe', 'please', 'i', 'want', 'need', 'show', 'below', 'less', 'than']);
  const tokens = cleanPrompt.split(/\s+/).filter(w => w.length > 1 && !stopWords.has(w));

  const isWorkout = /workout|gym|fitness|active|sport|run|training|exercise|athletic/i.test(prompt);
  const isGift = /gift|present|special|surprise|combo|pack|deal/i.test(prompt);
  const isWinter = /winter|cozy|cold|warm|hoodie|sweatshirt|fleece|heavy|sweater/i.test(prompt);
  const isSummer = /summer|hot|beach|sun|shorts|breeze|warm/i.test(prompt);
  const isStreet = /street|urban|drip|skate|camo|raw|screenprint|vintage|oversized/i.test(prompt);

  // Score individual products
  const scored = products.map(p => {
    let score = 10;
    const fullText = `${p.title} ${p.desc} ${p.tag}`.toLowerCase();

    // Keyword matching
    for (const t of tokens) {
      if (p.title.toLowerCase().includes(t)) score += 30;
      else if (p.tag.toLowerCase().includes(t)) score += 20;
      else if (fullText.includes(t)) score += 15;
    }

    // Semantic vibe boosts
    if (isWorkout) {
      if (/short|bermuda|fleece|active|mesh|sweat|cotton/i.test(fullText)) score += 25;
      if (/bandana|accessory/i.test(fullText)) score += 15;
    }
    if (isGift) {
      if (/sweatshirt|bandana|best seller|print/i.test(fullText)) score += 20;
    }
    if (isWinter) {
      if (/sweatshirt|heavy|terry|loopback|fleece|hoodie/i.test(fullText)) score += 30;
    }
    if (isSummer) {
      if (/short|bermuda|bandana|cotton|ripstop/i.test(fullText)) score += 30;
    }
    if (isStreet) {
      if (/camo|screenprint|oversized|archival|ripstop|terry/i.test(fullText)) score += 25;
    }

    // Availability bonus
    if (p.stock > 0) score += 10;

    return { ...p, _score: score };
  });

  // Sort descending by score
  scored.sort((a, b) => b._score - a._score);

  // Search candidate combos (prefer 2 or 3 items that satisfy budget)
  let bestCombo = null;
  let bestComboScore = -1;

  // 3-item combinations
  if (scored.length >= 3) {
    for (let i = 0; i < scored.length; i++) {
      for (let j = i + 1; j < scored.length; j++) {
        for (let k = j + 1; k < scored.length; k++) {
          const combo = [scored[i], scored[j], scored[k]];
          const totalPrice = combo.reduce((s, x) => s + x.price, 0);
          if (maxBudget && totalPrice > maxBudget) continue;

          const uniqueTags = new Set(combo.map(x => x.tag)).size;
          const comboScore = combo.reduce((s, x) => s + x._score, 0) + (uniqueTags * 15);
          if (comboScore > bestComboScore) {
            bestComboScore = comboScore;
            bestCombo = combo;
          }
        }
      }
    }
  }

  // 2-item combinations
  if (scored.length >= 2) {
    for (let i = 0; i < scored.length; i++) {
      for (let j = i + 1; j < scored.length; j++) {
        const combo = [scored[i], scored[j]];
        const totalPrice = combo.reduce((s, x) => s + x.price, 0);
        if (maxBudget && totalPrice > maxBudget) continue;

        const synergy = (combo[0].tag !== combo[1].tag) ? 25 : 10;
        const comboScore = combo[0]._score + combo[1]._score + synergy;
        if (comboScore > bestComboScore) {
          bestComboScore = comboScore;
          bestCombo = combo;
        }
      }
    }
  }

  // Fallback if no 2+ item combo fits strict budget
  if (!bestCombo) {
    const affordable = scored.filter(p => !maxBudget || p.price <= maxBudget);
    if (affordable.length > 0) {
      bestCombo = [affordable[0]];
    } else {
      const sortedByPrice = [...scored].sort((a, b) => a.price - b.price);
      bestCombo = sortedByPrice.slice(0, Math.min(2, sortedByPrice.length));
    }
  }

  // Remove internal _score
  const items = bestCombo.map(({ _score, ...p }) => p);

  // Apply 10% Bundle Combo Discount when 2 or more items are paired
  const originalPrice = Math.round(items.reduce((sum, it) => sum + it.price, 0) * 100) / 100;
  const discountPercent = items.length >= 2 ? 10 : 0;
  const discountAmount = Math.round(originalPrice * (discountPercent / 100) * 100) / 100;
  const bundlePrice = Math.round((originalPrice - discountAmount) * 100) / 100;

  // Curate dynamic title and summary
  let bundleTitle = 'SOLASTA // CURATED VIBE COMBO';
  if (isWorkout) bundleTitle = 'SOLASTA // COMPLETE WORKOUT UTILITY DROP';
  else if (isGift) bundleTitle = `SOLASTA // CURATED STREETWEAR GIFT SET${maxBudget ? ` (UNDER ₹${maxBudget})` : ''}`;
  else if (isWinter) bundleTitle = 'SOLASTA // HEAVY FLEECE WINTER DRIFT';
  else if (isSummer) bundleTitle = 'SOLASTA // SUMMER CITY BREEZE PACK';
  else if (items.length >= 2) bundleTitle = `SOLASTA // ${items[0].tag.toUpperCase()} & ${items[1].tag.toUpperCase()} SYNERGY`;

  const vibeSummary = items.length >= 2
    ? `Curated pairing of ${items.map(it => it.title).join(' + ')} with complementary street silhouettes. 10% Bundle Combo Discount auto-applied!`
    : `Curated single drop matching '${prompt}' within your budget constraints.`;

  return {
    success: true,
    bundleTitle,
    vibeSummary,
    items,
    itemCount: items.length,
    originalPrice,
    bundlePrice,
    discountPercent,
    discountAmount,
    savings: discountAmount,
    maxBudget: maxBudget || null
  };
});

route('GET', /^\/api\/settings$/, false, () => Object.fromEntries(all("SELECT k,v FROM settings WHERE k IN ('ticker','headline')").map(r => [r.k, r.v])));
route('POST', /^\/api\/auth\/register$/, false, ({ b }) => {
  const email = mail(b.email), pw = String(b.password || ''), name = str(b.name, 80) || (email || '').split('@')[0];
  if (!email || pw.length < 6) throw E(400, 'VALID EMAIL AND 6+ CHAR PASSWORD REQUIRED');
  if (email === ADMIN_EMAIL) throw E(400, 'RESERVED SYSTEM EMAIL');
  if (one('SELECT 1 FROM users WHERE email=?', email)) throw E(409, 'ACCOUNT ALREADY EXISTS — PLEASE SIGN IN');
  const salt = crypto.randomBytes(16).toString('hex'), id = 'USR-' + crypto.randomBytes(3).toString('hex').toUpperCase();
  run('INSERT INTO users VALUES(?,?,?,?,?,?)', id, name, email, salt, hashPw(pw, salt), today());
  return sess({ name, email }, 'consumer');
});
route('POST', /^\/api\/auth\/login$/, false, ({ b, ip }) => {
  const email = mail(b.email), u = email && one('SELECT * FROM users WHERE email=?', email);
  const ok = u && sameStr(hashPw(String(b.password || ''), u.salt), u.hash);
  throttle(ip, !!ok);
  if (!ok) throw E(401, 'INVALID CONSUMER EMAIL OR PASSWORD');
  return sess(u, 'consumer');
});
route('POST', /^\/api\/auth\/admin$/, false, ({ b, ip }) => {
  const ok = String(b.email || '').trim().toLowerCase() === ADMIN_EMAIL && sameStr(String(b.password || ''), ADMIN_PASSWORD);
  throttle(ip, ok);
  if (!ok) throw E(401, 'ACCESS DENIED: INVALID ADMIN CREDENTIALS');
  return sess({ name: 'ROOT ADMINISTRATOR', email: ADMIN_EMAIL }, 'admin');
});
route('GET', /^\/api\/me$/, false, ({ user }) => { if (!user) throw E(401, 'SESSION EXPIRED'); return { user: { role: user.role, name: user.name, email: user.email } }; });
route('POST', /^\/api\/orders$/, false, ({ b }) => createOrder(b));
route('GET', /^\/api\/orders\/track$/, false, ({ q }) => {
  const s = String(q.get('q') || '').trim().toLowerCase();
  if (s.length < 4) return [];
  return all('SELECT id,items,address,total,status,date FROM orders WHERE lower(id)=? OR lower(email)=? ORDER BY created_at DESC LIMIT 20', s, s);
});
route('POST', /^\/api\/contact$/, false, ({ b }) => {
  const email = mail(b.email), name = str(b.name, 100), message = str(b.message, 2000);
  if (!name || !email || !message) throw E(400, 'NAME, EMAIL AND MESSAGE REQUIRED');
  const id = 'MSG-' + crypto.randomBytes(3).toString('hex').toUpperCase();
  run('INSERT INTO messages VALUES(?,?,?,?,?,?,?)', id, name, email, str(b.subject, 120) || 'General', message, today(), 'Unread');
  return { id };
});
route('POST', /^\/api\/subscribe$/, false, ({ b }) => {
  const email = mail(b.email); if (!email) throw E(400, 'VALID EMAIL REQUIRED');
  run('INSERT OR IGNORE INTO subscribers VALUES(?,?)', email, today()); return { ok: true };
});

route('GET', /^\/api\/admin\/data$/, true, () => ({
  products: all(`SELECT ${PCOLS} FROM products ORDER BY id`),
  orders: all('SELECT id,customer,email,address,items,total,payment,status,date FROM orders ORDER BY created_at DESC'),
  users: all('SELECT id,name,email,joined FROM users ORDER BY joined DESC, id'),
  subscribers: all('SELECT email,date FROM subscribers ORDER BY date DESC'),
  messages: all('SELECT * FROM messages ORDER BY date DESC, id')
}));
route('POST', /^\/api\/admin\/products$/, true, ({ b }) => addProduct(b));
route('POST', /^\/api\/admin\/products\/bulk$/, true, ({ b }) => {
  if (!Array.isArray(b.products) || b.products.length > 500) throw E(400, 'PROVIDE 1–500 PRODUCTS');
  let n = 0; db.exec('BEGIN');
  try { for (const p of b.products) { addProduct(p); n++; } db.exec('COMMIT'); } catch (e) { db.exec('ROLLBACK'); throw e; }
  return { imported: n };
});
route('PUT', /^\/api(?:\/admin)?\/products\/(\d+)$/, false, async ({ b, m }) => {
  const id = Number(m[1]);
  let items = [];
  try {
    const raw = await fs.promises.readFile(SEED_FILE, 'utf8');
    items = JSON.parse(raw);
  } catch {
    items = [];
  }
  const target = items.find(p => Number(p.id) === id);
  if (!target) throw E(404, 'PRODUCT NOT FOUND');

  if (b.title || b.name) {
    const t = str(b.title || b.name, 120);
    target.title = t;
    target.name = t;
  }
  if (b.price !== undefined && b.price !== '') {
    const pr = Number(b.price);
    if (!isNaN(pr) && pr >= 0) target.price = Math.round(pr * 100) / 100;
  }
  if (b.tag || b.category) {
    const tg = str(b.tag || b.category, 50);
    target.tag = tg;
    target.category = tg;
  }
  if (b.stock !== undefined && b.stock !== '') {
    const st = parseInt(b.stock, 10);
    if (!isNaN(st) && st >= 0) target.stock = st;
  }
  if (b.image) target.image = img(b.image);
  if (b.desc || b.description) {
    const d = str(b.desc || b.description, 600);
    target.desc = d;
    target.description = d;
  }

  await fs.promises.writeFile(SEED_FILE, JSON.stringify(items, null, 2), 'utf8');

  try {
    run('UPDATE products SET title=?,price=?,stock=?,tag=?,image=?,descr=? WHERE id=?', target.title, target.price, target.stock, target.tag, target.image, target.desc, target.id);
  } catch (e) {}

  return target;
});

route('DELETE', /^\/api(?:\/admin)?\/products\/(\d+)$/, false, async ({ m }) => {
  const id = Number(m[1]);
  let items = [];
  try {
    const raw = await fs.promises.readFile(SEED_FILE, 'utf8');
    items = JSON.parse(raw);
  } catch {
    items = [];
  }
  const idx = items.findIndex(p => Number(p.id) === id);
  if (idx === -1) throw E(404, 'PRODUCT NOT FOUND');
  items.splice(idx, 1);
  await fs.promises.writeFile(SEED_FILE, JSON.stringify(items, null, 2), 'utf8');

  try {
    run('DELETE FROM products WHERE id=?', id);
  } catch (e) {}

  return { ok: true, message: 'PRODUCT DELETED' };
});
route('PATCH', /^\/api\/admin\/orders\/([\w-]+)\/status$/, true, ({ m }) => {
  const o = one('SELECT status FROM orders WHERE id=?', m[1]); if (!o) throw E(404, 'ORDER NOT FOUND');
  const s = o.status === 'Pending' ? 'Fulfilled' : 'Pending'; run('UPDATE orders SET status=? WHERE id=?', s, m[1]); return { status: s };
});
route('PATCH', /^\/api\/admin\/messages\/([\w-]+)\/status$/, true, ({ m }) => {
  const o = one('SELECT status FROM messages WHERE id=?', m[1]); if (!o) throw E(404, 'MESSAGE NOT FOUND');
  const s = o.status === 'Unread' ? 'Resolved' : 'Unread'; run('UPDATE messages SET status=? WHERE id=?', s, m[1]); return { status: s };
});
route('PUT', /^\/api\/admin\/settings$/, true, ({ b }) => {
  for (const k of ['ticker', 'headline']) if (typeof b[k] === 'string') run('INSERT INTO settings VALUES(?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v', k, str(b[k], 600));
  return { ok: true };
});
route('POST', /^\/api\/admin\/reset$/, true, () => {
  db.exec("DELETE FROM products; DELETE FROM orders; DELETE FROM users; DELETE FROM subscribers; DELETE FROM messages; DELETE FROM settings WHERE k IN ('ticker','headline'); DELETE FROM sqlite_sequence WHERE name='products';");
  seed(); return { ok: true };
});

// ---- http & CORS ----
const CORS_HEADERS = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Methods': 'GET, POST, PUT, PATCH, DELETE, OPTIONS',
  'Access-Control-Allow-Headers': 'Content-Type, Authorization, X-Requested-With'
};

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript',
  '.css': 'text/css',
  '.json': 'application/json',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.svg': 'image/svg+xml',
  '.ico': 'image/x-icon'
};

const send = (res, code, data, type = 'application/json') => {
  res.writeHead(code, {
    'Content-Type': type,
    'X-Content-Type-Options': 'nosniff',
    'Cache-Control': 'no-store',
    ...CORS_HEADERS
  });
  res.end(typeof data === 'string' || Buffer.isBuffer(data) ? data : JSON.stringify(data));
};

const readBody = req => new Promise((ok, no) => {
  let n = 0; const c = [];
  req.on('data', d => { n += d.length; if (n > 5e6) { no(E(413, 'PAYLOAD TOO LARGE')); req.destroy(); } else c.push(d); });
  req.on('end', () => {
    try {
      const raw = Buffer.concat(c).toString('utf8').trim();
      ok(raw ? JSON.parse(raw) : {});
    } catch {
      no(E(400, 'INVALID JSON'));
    }
  });
  req.on('error', err => no(err));
});

http.createServer(async (req, res) => {
  // CORS Preflight
  if (req.method === 'OPTIONS') {
    res.writeHead(204, CORS_HEADERS);
    return res.end();
  }

  const url = new URL(req.url, 'http://x');
  try {
    if (url.pathname.startsWith('/api/')) {
      const ip = req.socket.remoteAddress, auth = (req.headers.authorization || '').replace(/^Bearer /, '');
      const user = verify(auth);
      for (const [method, re, admin, fn] of R) {
        const m = url.pathname.match(re);
        if (method !== req.method || !m) continue;
        if (admin && (!user || user.role !== 'admin')) throw E(401, 'ADMIN AUTHENTICATION REQUIRED');
        const b = ['POST', 'PUT', 'PATCH'].includes(method) ? await readBody(req) : {};
        const result = await fn({ b, m, ip, user, q: url.searchParams, res });
        if (res.writableEnded) return;
        const statusCode = (result && typeof result === 'object' && result.__status) ? result.__status : 200;
        if (result && typeof result === 'object' && '__status' in result) {
          delete result.__status;
        }
        return send(res, statusCode, result);
      }
      throw E(404, 'NOT FOUND');
    }

    // Static files: check public/ or root
    let f;
    if (url.pathname === '/' || url.pathname === '/index.html') {
      const p1 = path.join(PUBLIC, 'index.html');
      const p2 = path.join(__dirname, 'index.html');
      f = fs.existsSync(p1) ? p1 : p2;
    } else {
      const p1 = path.normalize(path.join(PUBLIC, decodeURIComponent(url.pathname)));
      const p2 = path.normalize(path.join(__dirname, decodeURIComponent(url.pathname)));
      if (fs.existsSync(p1) && !fs.statSync(p1).isDirectory()) {
        f = p1;
      } else if (fs.existsSync(p2) && !fs.statSync(p2).isDirectory()) {
        f = p2;
      } else {
        const idx = path.join(PUBLIC, 'index.html');
        f = fs.existsSync(idx) ? idx : path.join(__dirname, 'index.html');
      }
    }

    send(res, 200, fs.readFileSync(f), MIME[path.extname(f)] || 'application/octet-stream');
  } catch (e) {
    const statusCode = (typeof e.code === 'number' && e.code >= 100 && e.code < 600)
      ? e.code
      : (e.statusCode || 500);
    if (statusCode === 500) console.error(e);
    send(res, statusCode, { error: e.message || 'SERVER ERROR' });
  }
}).listen(PORT, () => console.log(`SOLASTA running → http://localhost:${PORT}`));
