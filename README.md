# SOLASTA — Full-Stack Streetwear Store

Node.js (>= 22.13) + built-in SQLite + your neo-brutalist front-end. **Zero npm dependencies.**

    cd solasta-fullstack
    npm start            # or: node server.js
    open http://localhost:3000

Admin login: `admin@solasta.io` / `SOLASTA_ADMIN_2026`
Change for real use: `ADMIN_EMAIL=... ADMIN_PASSWORD=... TOKEN_SECRET=... PORT=8080 npm start`

## Structure
- `server.js` — REST API, SQLite schema, auth, static hosting
- `public/index.html` — storefront + admin console (calls `/api/*`)
- `seed-products.json` — catalog loaded on first run
- `data/solasta.db` — created automatically (delete to start fresh)

## What lives on the server
- Consumer accounts: scrypt-hashed passwords, signed 12h tokens
- Admin login: checked server-side; every `/api/admin/*` route needs an admin token
- Checkout: server re-prices from the DB, enforces stock, applies the 15% rule (2+ items or URBAN15), deducts stock atomically
- Orders, contact messages, subscribers, products, and the storefront ticker/headline are all in SQLite
- Excel: export (5 sheets) and import (bulk products) use SheetJS in the browser; import is saved through the API

## Notes
- Text inputs are HTML-escaped on save, so a name like `Tom & Jerry` appears as `Tom &amp; Jerry` in the Excel export.
- Payments are recorded only (no card processor). Add Stripe/Razorpay before taking real money.
- For public hosting put it behind HTTPS (Caddy/nginx/Render/Railway) and set the env vars above.
