# GrandLandPlayerShop

Lightweight player chest sign shop plugin for Paper servers (pure Java 17 / Paper API + Vault, zero NMS) built to work cleanly with **single & double chests** and **GriefDefender claims / rented admin shop stalls**.

## Creating a Shop (Merchant+)
Place a **Wall Sign** directly on any single or double chest inside your claim or rented stall:
- **Line 1:** `[Shop]`
- **Line 2:** `<amount>` (e.g., `1`, `16`, `64`)
- **Line 3:** `<price>` — `50` (Buy), `B 50`, `S 25`, or `B 50 : S 25` (both!)
- **Line 4:** *(leave blank — auto-detects the item inside the chest, or right-click the sign while holding the item!)*

## Features
- **Single & Double Chest Support:** Uses full double-chest inventory, protects both halves + wall sign from breaking, explosions, and hopper extraction (hopper restocking still works!).
- **GriefDefender Rented-Stall Ready:** Customers can click shop signs inside protected claims and rented admin sub-claims while GriefDefender keeps the chest itself locked against theft.
- **Exact Item Support & Anti-Scam Preview:** Preserves enchantments, potions, armor trims, and custom XP Bottles; Shift+Right-Click any shop sign to preview exact enchantments/lore & stock before buying.
- **Offline Payouts:** Deposits directly to offline owners via Vault and shows a login summary when they return.

## Commands & Permissions
- `/pshop [help|list]` (aliases `/playershop`, `/chestshop`) — `grandlandplayershop.use` (`default`)
- Create shops — `grandlandplayershop.create` (`merchant`+)
- `/pshop reload` & break any shop — `grandlandplayershop.admin` (`admin`)

## Build
```bash
node build.mjs
```
Produces `dist/GrandLandPlayerShop-1.0.0.jar`.
