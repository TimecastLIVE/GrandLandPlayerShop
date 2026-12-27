# GrandLandPlayerShop (`v1.2.0`)

Lightweight player chest sign shop plugin for Paper servers (pure Java 17 / Paper API + Vault + GriefDefender, zero NMS) built to work cleanly with **single & double chests**, **Browse Shops**, and **GriefDefender claims / auto-priced rented admin shop stalls**.

## Creating a Shop (Merchant+)
Place a **Wall Sign** directly on any single or double chest inside your claim or rented stall:
- **Line 1:** `[Shop]`
- **Line 2:** `<amount>` (`1`–`64`, leave blank for `1`) — **or `any` / `browse` for a Browse Shop!**
- **Line 3:** `<price>` (`k`/`m` shorthand supported, e.g. `2.5k`) — `50` (Buy), `B 50`, `S 25`, or `B 50 : S 25` (both!)
- **Line 4:** *(leave blank — auto-detects the item inside the chest, or right-click the sign while holding the item!)*

## Features
- **Single & Double Chest Support + Live Sign Refresh:** Uses full double-chest inventory, auto-refreshes stock counts on restock, allows normal owner left-click sign breaking, and protects both halves + wall sign from non-owner breaks, explosions, pistons, and hopper extraction (hopper restocking still works!).
- **Browse Shop Mode (`any` / `browse` on Line 2):** Fill a chest with mixed items (e.g., Enchanted Books, trims, gear) at one flat price — customers Right-Click the `[Browse Shop]` sign to open a safe virtual Browse GUI and pick the exact item they want while the real chest stays locked.
- **Market World Floor Protection & Auto-Priced Stall Rent (`v1.2.0`):**
  - Blocks non-admins from breaking the `market` world floor (`Y <= -61`).
  - Supports **`[gd]` + `rent auto [min] [max]`** on GriefDefender stall rent signs — automatically calculates daily rent from stall area (`⛃1.50/block/day`) + spawn proximity bonus (up to `+⛃200/day` near spawn, scaling to `⛃0` at `150m`, rounded to nearest `⛃5`). Preview anytime with `/pshop rentprice`.
- **GriefDefender Rented-Stall Ready:** Customers can click shop signs inside protected claims and rented admin sub-claims while GriefDefender keeps the chest itself locked against theft.
- **Exact Item Support & Anti-Scam Preview:** Preserves enchantments, potions, armor trims, and custom XP Bottles; Shift+Right-Click any shop sign to preview exact enchantments/lore & stock before buying.
- **Offline Payouts:** Deposits directly to offline owners via Vault (`0%` tax) and shows a login summary when they return.

## Commands & Permissions
- `/pshop [help|info|list|price <price>|amount <1-64>|rentprice]` *(aliases `/playershop`, `/chestshop`)* — `grandlandplayershop.use` (`default`)
- Create & edit own shops — `grandlandplayershop.create` (`merchant`+)
- `/pshop reload`, auto-rent signs & break any shop — `grandlandplayershop.admin` (`admin`)

## Build
```bash
node build.mjs
```
Produces `dist/GrandLandPlayerShop-1.2.0.jar`.
