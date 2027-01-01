package com.grandland.playershop;

import com.griefdefender.api.GriefDefender;
import com.griefdefender.api.claim.Claim;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.DoubleChest;
import org.bukkit.block.Sign;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.WallSign;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class GrandLandPlayerShopPlugin extends JavaPlugin implements Listener, TabCompleter {

    private static final Pattern BUY_PAT = Pattern.compile("(?i)\\bb\\s*[:=]?\\s*([0-9][0-9,]*(?:\\.[0-9]+)?\\s*[km]?)");
    private static final Pattern SELL_PAT = Pattern.compile("(?i)\\bs\\s*[:=]?\\s*([0-9][0-9,]*(?:\\.[0-9]+)?\\s*[km]?)");
    private static final Pattern PLAIN_NUM = Pattern.compile("(?i)^\\s*([0-9][0-9,]*(?:\\.[0-9]+)?\\s*[km]?)\\s*$");

    private Economy economy;
    private File dataFile;

    // Config
    private String currencySymbol;
    private double shopTax;
    private boolean blockHopperExtract;

    // Market World Floor Protection & Auto Stall Rent
    private String marketWorldName;
    private boolean marketFloorProtect;
    private int marketFloorMaxY;
    private double marketRentPerBlock;
    private double marketRentProximityMax;
    private double marketRentMaxDist;
    private int marketRentRoundTo;

    // signLocKey -> ShopRecord
    private final Map<String, ShopRecord> shops = new LinkedHashMap<>();
    // chestLocKey -> signLocKey (fast lookup for protection / double-chest safety)
    private final Map<String, String> chestToSign = new HashMap<>();
    // Offline owner sales summary
    private final Map<UUID, OfflineSummary> pendingSummaries = new HashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();

        if (!setupVault()) {
            getLogger().severe("Vault Economy not found! Disabling GrandLandPlayerShop.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.dataFile = new File(getDataFolder(), "shops.yml");
        loadData();

        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("pshop") != null) {
            getCommand("pshop").setExecutor(this);
            getCommand("pshop").setTabCompleter(this);
        }

        getLogger().info("GrandLandPlayerShop v" + getDescription().getVersion()
            + " enabled (" + shops.size() + " player shops loaded).");
    }

    @Override
    public void onDisable() {
        saveData();
    }

    private void loadSettings() {
        reloadConfig();
        this.currencySymbol = getConfig().getString("currency-symbol", "\u26C3");
        this.shopTax = Math.max(0.0, Math.min(0.5, getConfig().getDouble("shop-tax", 0.0)));
        this.blockHopperExtract = getConfig().getBoolean("block-hopper-extract", true);

        this.marketWorldName = getConfig().getString("market.world", "market").trim();
        this.marketFloorProtect = getConfig().getBoolean("market.floor-protection-enabled", true);
        this.marketFloorMaxY = getConfig().getInt("market.floor-max-y", -61);
        this.marketRentPerBlock = Math.max(0.0, getConfig().getDouble("market.auto-rent.rate-per-block", 1.5));
        this.marketRentProximityMax = Math.max(0.0, getConfig().getDouble("market.auto-rent.proximity-max-bonus", 200.0));
        this.marketRentMaxDist = Math.max(1.0, getConfig().getDouble("market.auto-rent.proximity-max-distance", 150.0));
        this.marketRentRoundTo = Math.max(1, getConfig().getInt("market.auto-rent.round-to", 5));
    }

    private boolean setupVault() {
        if (getServer().getPluginManager().getPlugin("Vault") == null) return false;
        RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null) return false;
        this.economy = rsp.getProvider();
        return this.economy != null;
    }

    // -------------------- Market Floor Protection & Auto Stall Rent --------------------

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onAutoRentSign(SignChangeEvent event) {
        String l0 = ChatColor.stripColor(event.getLine(0) != null ? event.getLine(0) : "").trim();
        if (!l0.equalsIgnoreCase("[gd]")) return;

        String l1 = ChatColor.stripColor(event.getLine(1) != null ? event.getLine(1) : "").trim();
        if (!l1.toLowerCase(Locale.ROOT).startsWith("rent auto")) return;

        Player player = event.getPlayer();
        if (!player.hasPermission("grandlandplayershop.admin")) return;

        RentCalc calc = calculateStallRent(event.getBlock().getLocation());
        if (calc == null) {
            player.sendMessage(color("&8[&6Market Rent&8] &cPlace the &e[gd] &crent sign inside a GriefDefender stall claim!"));
            return;
        }

        // Preserve any trailing min/max arguments (e.g. "rent auto 1 7" -> "rent 245d 1 7")
        String tail = l1.substring("rent auto".length()).trim();
        String rewritten = tail.isEmpty() ? ("rent " + calc.dailyRent + "d") : ("rent " + calc.dailyRent + "d " + tail);
        event.setLine(1, rewritten);

        player.sendMessage(color("&8[&6Market Rent&8] &aAuto-priced stall at &e" + formatMoney(calc.dailyRent) + "/day "
            + "&7(" + calc.area + " blocks \u00d7 " + formatMoney(marketRentPerBlock) + " = " + formatMoney(calc.sizeCost)
            + " + " + formatMoney(calc.proxBonus) + " proximity @ " + (int) Math.round(calc.distance) + "m)"));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMarketFloorBreak(BlockBreakEvent event) {
        if (!marketFloorProtect || marketWorldName.isEmpty()) return;
        Block block = event.getBlock();
        if (!block.getWorld().getName().equalsIgnoreCase(marketWorldName)) return;
        if (block.getY() > marketFloorMaxY) return;

        Player player = event.getPlayer();
        if (player.hasPermission("grandlandplayershop.admin")) return;

        event.setCancelled(true);
        player.sendMessage(color("&8[&6Market&8] &cYou cannot dig into the floor in the Market world — build above ground only!"));
    }

    private RentCalc calculateStallRent(Location loc) {
        if (getServer().getPluginManager().getPlugin("GriefDefender") == null) return null;
        World world = loc.getWorld();
        if (world == null) return null;
        try {
            Claim claim = GriefDefender.getCore().getClaimAt(world.getUID(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
            if (claim == null || claim.isWilderness()) return null;

            int area = Math.max(1, claim.getArea());
            double cx = (claim.getLesserBoundaryCorner().getX() + claim.getGreaterBoundaryCorner().getX()) / 2.0;
            double cz = (claim.getLesserBoundaryCorner().getZ() + claim.getGreaterBoundaryCorner().getZ()) / 2.0;
            Location spawn = world.getSpawnLocation();
            double dist = Math.hypot(cx - spawn.getX(), cz - spawn.getZ());

            double sizeCost = round2(area * marketRentPerBlock);
            double factor = Math.max(0.0, 1.0 - (dist / marketRentMaxDist));
            double proxBonus = round2(factor * marketRentProximityMax);
            double raw = sizeCost + proxBonus;
            int daily = Math.max(marketRentRoundTo, (int) (Math.round(raw / marketRentRoundTo) * marketRentRoundTo));
            return new RentCalc(area, dist, sizeCost, proxBonus, daily);
        } catch (Throwable t) {
            getLogger().warning("Could not compute GD stall rent: " + t.getMessage());
            return null;
        }
    }

    // -------------------- Shop Creation (SignChangeEvent) --------------------

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSignChange(SignChangeEvent event) {
        String line0 = ChatColor.stripColor(event.getLine(0) != null ? event.getLine(0) : "").trim();
        if (!line0.equalsIgnoreCase("[Shop]")) {
            return;
        }

        Player player = event.getPlayer();
        if (!player.hasPermission("grandlandplayershop.create") && !player.hasPermission("grandlandplayershop.admin")) {
            player.sendMessage(color("&8[&6Player Shop&8] &cCreating chest shops unlocks at &6Merchant &crank!"));
            return;
        }

        Block signBlock = event.getBlock();
        Block chestBlock = getAttachedChestBlock(signBlock);
        if (chestBlock == null) {
            player.sendMessage(color("&8[&6Player Shop&8] &cPlace the &e[Shop] &cwall sign directly on a single or double chest!"));
            return;
        }

        // Prevent duplicate shop on same chest (including other half of a double chest)
        if (findShopForChestBlock(chestBlock) != null) {
            player.sendMessage(color("&8[&6Player Shop&8] &cThis chest already has a shop sign attached."));
            return;
        }

        // Parse amount or Browse mode (Line 2)
        String amtStr = ChatColor.stripColor(event.getLine(1) != null ? event.getLine(1) : "").trim();
        boolean browseMode = amtStr.equalsIgnoreCase("any") || amtStr.equalsIgnoreCase("browse");
        int amount;
        if (browseMode || amtStr.isEmpty()) {
            amount = 1;
        } else {
            try {
                amount = Integer.parseInt(amtStr);
            } catch (NumberFormatException e) {
                player.sendMessage(color("&8[&6Player Shop&8] &cLine 2 must be a quantity (&e1&c-&e64&c), blank for 1, or &eany &cfor a Browse Shop."));
                return;
            }
        }
        if (amount < 1 || amount > 2304) {
            player.sendMessage(color("&8[&6Player Shop&8] &cQuantity must be between &e1 &cand &e2304&c."));
            return;
        }

        // Parse prices (Line 3): "50" | "B 50" | "S 25" | "B 50 : S 25"
        String priceStr = ChatColor.stripColor(event.getLine(2) != null ? event.getLine(2) : "").trim();
        double[] parsedPrices = parsePrices(priceStr);
        double buyPrice = parsedPrices[0];
        double sellPrice = parsedPrices[1];

        if (browseMode) {
            if (buyPrice <= 0.0) {
                player.sendMessage(color("&8[&6Player Shop&8] &cBrowse Shops require a Buy price on Line 3 (e.g. &e500 &cor &e1k&c)."));
                return;
            }
            sellPrice = -1.0;
        } else if (buyPrice <= 0.0 && sellPrice <= 0.0) {
            player.sendMessage(color("&8[&6Player Shop&8] &cLine 3 must be a price: &e50 &7(buy), &eB 50&7, &eS 25&7, or &eB 50 : S 25&c."));
            return;
        }

        // Auto-detect item from chest's first non-empty slot (standard shops only)
        ItemStack template = null;
        if (!browseMode && chestBlock.getState() instanceof Chest chest) {
            Inventory inv = chest.getInventory();
            for (ItemStack it : inv.getContents()) {
                if (it != null && it.getType() != Material.AIR) {
                    template = it.clone();
                    template.setAmount(1);
                    break;
                }
            }
        }

        String signKey = locKey(signBlock.getLocation());
        ShopRecord rec = new ShopRecord(
            signBlock.getWorld().getName(),
            signBlock.getX(), signBlock.getY(), signBlock.getZ(),
            chestBlock.getX(), chestBlock.getY(), chestBlock.getZ(),
            player.getUniqueId(), player.getName(),
            amount, round2(buyPrice), round2(sellPrice), template, browseMode
        );
        shops.put(signKey, rec);
        indexChestHalves(chestBlock, signKey);
        saveData();

        // Format sign lines cleanly
        String[] formatted = formatSignLines(rec, chestBlock);
        for (int i = 0; i < 4; i++) {
            event.setLine(i, formatted[i]);
        }

        if (browseMode) {
            player.sendMessage(color("&8[&6Player Shop&8] &aBrowse Shop created at &e" + formatMoney(rec.buyPrice)
                + " &aeach! Customers can Right-Click the sign to browse & buy any item in the chest."));
        } else if (template == null) {
            player.sendMessage(color("&8[&6Player Shop&8] &aShop sign created! &eNow right-click the sign while holding the item you want to trade &7(or stock the chest and click the sign)."));
        } else {
            player.sendMessage(color("&8[&6Player Shop&8] &aShop created for &e" + amount + "x " + friendlyItemName(template)
                + " &7(" + describePrices(rec) + ")!"));
        }
    }

    // -------------------- Customer & Owner Sign Interaction --------------------

    // Note: ignoreCancelled is FALSE intentionally so customers can click [Shop] signs
    // inside protected GriefDefender claims & rented admin shop stalls while the chest stays locked!
    @EventHandler(priority = EventPriority.HIGH)
    public void onPlayerInteract(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_BLOCK && action != Action.LEFT_CLICK_BLOCK) return;

        Block clicked = event.getClickedBlock();
        if (clicked == null || !(clicked.getState() instanceof Sign)) return;

        String signKey = locKey(clicked.getLocation());
        ShopRecord rec = shops.get(signKey);
        if (rec == null) return;

        Player player = event.getPlayer();
        boolean isOwner = rec.owner.equals(player.getUniqueId());
        boolean isAdmin = player.hasPermission("grandlandplayershop.admin");

        // Allow owner/admin to break sign on normal left-click
        if (action == Action.LEFT_CLICK_BLOCK && (isOwner || isAdmin)) {
            return;
        }

        // Cancel sign editing GUI & allow our trade handler to run even in protected claims
        event.setUseInteractedBlock(Event.Result.DENY);
        event.setCancelled(true);

        Block chestBlock = getShopChestBlock(rec);
        if (chestBlock == null || !(chestBlock.getState() instanceof Chest chest)) {
            player.sendMessage(color("&8[&6Player Shop&8] &cThe chest for this shop is missing!"));
            return;
        }

        // Browse Shop mode: open virtual Browse GUI so customers can pick any item in the chest
        if (rec.browseMode) {
            if (!isOwner && !isAdmin && !player.hasPermission("grandlandplayershop.use")) {
                player.sendMessage(color("&cYou don't have permission to use player shops."));
                return;
            }
            openBrowseGui(player, rec, clicked, chestBlock, chest);
            return;
        }

        // Owner binding an unbound shop item
        if (rec.item == null) {
            if (!isOwner && !isAdmin) {
                player.sendMessage(color("&8[&6Player Shop&8] &eThis shop hasn't been stocked with an item yet."));
                return;
            }
            ItemStack hand = player.getInventory().getItemInMainHand();
            ItemStack chosen = null;
            if (hand != null && hand.getType() != Material.AIR) {
                chosen = hand.clone();
                chosen.setAmount(1);
            } else {
                for (ItemStack it : chest.getInventory().getContents()) {
                    if (it != null && it.getType() != Material.AIR) {
                        chosen = it.clone();
                        chosen.setAmount(1);
                        break;
                    }
                }
            }
            if (chosen == null) {
                player.sendMessage(color("&8[&6Player Shop&8] &eHold the item you want to trade (or place it in the chest) and right-click the sign!"));
                return;
            }
            rec.item = chosen;
            saveData();
            refreshSign(clicked, rec, chestBlock);
            player.sendMessage(color("&8[&6Player Shop&8] &aShop bound to &e" + friendlyItemName(chosen) + "&a!"));
            return;
        }

        // Shift + Right-Click previews exact item details (enchantments/lore/stock) for anyone
        if (action == Action.RIGHT_CLICK_BLOCK && player.isSneaking()) {
            sendShopPreview(player, rec, chest.getInventory());
            return;
        }

        // Owner clicking their own sign gets status/stock readout
        if (isOwner) {
            sendShopPreview(player, rec, chest.getInventory());
            return;
        }

        if (!player.hasPermission("grandlandplayershop.use") && !isAdmin) {
            player.sendMessage(color("&cYou don't have permission to use player shops."));
            return;
        }

        // Decide BUY vs SELL based on click & shop mode
        boolean canBuy = rec.buyPrice > 0.0;
        boolean canSell = rec.sellPrice > 0.0;

        if (canBuy && canSell) {
            if (action == Action.RIGHT_CLICK_BLOCK) {
                processBuy(player, rec, chest, clicked, chestBlock);
            } else {
                processSell(player, rec, chest, clicked, chestBlock);
            }
        } else if (canBuy) {
            if (action == Action.RIGHT_CLICK_BLOCK) {
                processBuy(player, rec, chest, clicked, chestBlock);
            } else {
                sendShopPreview(player, rec, chest.getInventory());
            }
        } else if (canSell) {
            if (action == Action.RIGHT_CLICK_BLOCK || action == Action.LEFT_CLICK_BLOCK) {
                processSell(player, rec, chest, clicked, chestBlock);
            }
        }
    }

    private void processBuy(Player buyer, ShopRecord rec, Chest chest, Block signBlock, Block chestBlock) {
        Inventory chestInv = chest.getInventory();
        int stock = countMatching(chestInv, rec.item);
        if (stock < rec.amount) {
            buyer.sendMessage(color("&8[&6Player Shop&8] &cThis shop is out of stock! &7(Needs " + rec.amount + ", has " + stock + ")"));
            refreshSign(signBlock, rec, chestBlock);
            return;
        }

        if (!hasSpaceFor(buyer.getInventory(), rec.item, rec.amount)) {
            buyer.sendMessage(color("&8[&6Player Shop&8] &cYour inventory doesn't have enough space for &e" + rec.amount + "x " + friendlyItemName(rec.item) + "&c."));
            return;
        }

        if (!economy.has(buyer, rec.buyPrice)) {
            buyer.sendMessage(color("&8[&6Player Shop&8] &cYou need &e" + formatMoney(rec.buyPrice) + " &cto buy this."));
            return;
        }

        EconomyResponse withdraw = economy.withdrawPlayer(buyer, rec.buyPrice);
        if (!withdraw.transactionSuccess()) {
            buyer.sendMessage(color("&cPayment failed: " + withdraw.errorMessage));
            return;
        }

        double ownerGets = round2(rec.buyPrice * (1.0 - shopTax));
        OfflinePlayer owner = Bukkit.getOfflinePlayer(rec.owner);
        EconomyResponse deposit = economy.depositPlayer(owner, ownerGets);
        if (!deposit.transactionSuccess()) {
            economy.depositPlayer(buyer, rec.buyPrice); // refund
            buyer.sendMessage(color("&cTransaction failed — your payment was refunded."));
            return;
        }

        // Transfer exact items from chest -> buyer
        removeMatching(chestInv, rec.item, rec.amount);
        giveItems(buyer, rec.item, rec.amount);

        rec.totalTrades++;
        rec.totalVolume = round2(rec.totalVolume + rec.buyPrice);
        refreshSign(signBlock, rec, chestBlock);

        buyer.playSound(buyer.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.7f, 1.3f);
        buyer.sendMessage(color("&8[&6Player Shop&8] &aBought &e" + rec.amount + "x " + friendlyItemName(rec.item)
            + " &afrom &e" + rec.ownerName + " &afor &e" + formatMoney(rec.buyPrice) + "&a."));

        boolean reported = recordActivityReport(
            rec.owner, rec.ownerName, "pshop", "sale", buyer.getName(),
            friendlyItemName(rec.item), rec.amount, ownerGets, rec.buyPrice, Math.max(0.0, round2(rec.buyPrice - ownerGets)),
            rec.world + " (" + rec.signX + ", " + rec.signY + ", " + rec.signZ + ")"
        );
        notifyOwner(rec.owner, "&8[&6Player Shop&8] &e" + buyer.getName() + " &abought &e" + rec.amount
            + "x " + friendlyItemName(rec.item) + " &afor &e+" + formatMoney(ownerGets) + "&a!", ownerGets, rec.amount, true, !reported);
        saveData();
    }

    private void processSell(Player seller, ShopRecord rec, Chest chest, Block signBlock, Block chestBlock) {
        int has = countMatching(seller.getInventory(), rec.item);
        if (has < rec.amount) {
            seller.sendMessage(color("&8[&6Player Shop&8] &cYou need at least &e" + rec.amount + "x " + friendlyItemName(rec.item) + " &cto sell here."));
            return;
        }

        Inventory chestInv = chest.getInventory();
        if (!hasSpaceFor(chestInv, rec.item, rec.amount)) {
            seller.sendMessage(color("&8[&6Player Shop&8] &cThis shop chest is full!"));
            return;
        }

        OfflinePlayer owner = Bukkit.getOfflinePlayer(rec.owner);
        if (!economy.has(owner, rec.sellPrice)) {
            seller.sendMessage(color("&8[&6Player Shop&8] &e" + rec.ownerName + " &cdoesn't have enough funds to buy right now."));
            return;
        }

        EconomyResponse withdraw = economy.withdrawPlayer(owner, rec.sellPrice);
        if (!withdraw.transactionSuccess()) {
            seller.sendMessage(color("&cTransaction failed: shop owner could not be charged."));
            return;
        }

        double sellerGets = round2(rec.sellPrice * (1.0 - shopTax));
        EconomyResponse deposit = economy.depositPlayer(seller, sellerGets);
        if (!deposit.transactionSuccess()) {
            economy.depositPlayer(owner, rec.sellPrice); // refund
            seller.sendMessage(color("&cTransaction failed — please try again."));
            return;
        }

        // Transfer exact items from seller -> chest
        removeMatching(seller.getInventory(), rec.item, rec.amount);
        addItems(chestInv, rec.item, rec.amount);

        rec.totalTrades++;
        rec.totalVolume = round2(rec.totalVolume + rec.sellPrice);
        refreshSign(signBlock, rec, chestBlock);

        seller.playSound(seller.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.7f, 1.3f);
        seller.sendMessage(color("&8[&6Player Shop&8] &aSold &e" + rec.amount + "x " + friendlyItemName(rec.item)
            + " &ato &e" + rec.ownerName + " &afor &e+" + formatMoney(sellerGets) + "&a."));

        boolean reported = recordActivityReport(
            rec.owner, rec.ownerName, "pshop", "purchase", seller.getName(),
            friendlyItemName(rec.item), rec.amount, -rec.sellPrice, rec.sellPrice, 0.0,
            rec.world + " (" + rec.signX + ", " + rec.signY + ", " + rec.signZ + ")"
        );
        notifyOwner(rec.owner, "&8[&6Player Shop&8] &e" + seller.getName() + " &esold &e" + rec.amount
            + "x " + friendlyItemName(rec.item) + " &eto your shop for &c-" + formatMoney(rec.sellPrice) + "&e.", -rec.sellPrice, rec.amount, false, !reported);
        saveData();
    }

    private void notifyOwner(UUID ownerId, String onlineMsg, double deltaMoney, int items, boolean isSale, boolean recordLegacyOffline) {
        Player online = Bukkit.getPlayer(ownerId);
        if (online != null && online.isOnline()) {
            online.sendMessage(color(onlineMsg));
        } else if (recordLegacyOffline) {
            OfflineSummary sum = pendingSummaries.computeIfAbsent(ownerId, k -> new OfflineSummary());
            if (isSale) {
                sum.earned = round2(sum.earned + deltaMoney);
                sum.itemsSold += items;
            } else {
                sum.spent = round2(sum.spent + Math.abs(deltaMoney));
                sum.itemsBought += items;
            }
        }
    }

    private boolean recordActivityReport(
        UUID playerUuid, String playerName, String source, String action,
        String actorName, String itemName, int quantity, double amountDelta,
        double grossAmount, double taxAmount, String details
    ) {
        try {
            org.bukkit.plugin.Plugin p = Bukkit.getPluginManager().getPlugin("GrandLandReports");
            if (p == null || !p.isEnabled()) return false;
            java.lang.reflect.Method m = p.getClass().getMethod(
                "record",
                UUID.class, String.class, String.class, String.class,
                String.class, String.class, int.class, double.class,
                double.class, double.class, String.class
            );
            Object res = m.invoke(null, playerUuid, playerName, source, action,
                actorName, itemName, quantity, amountDelta, grossAmount, taxAmount, details);
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void sendShopPreview(Player player, ShopRecord rec, Inventory chestInv) {
        int stock = countMatching(chestInv, rec.item);
        player.sendMessage(color("&8&m-----------------------------------------------------"));
        player.sendMessage(color("&6&lPlayer Shop &7by &e" + rec.ownerName));
        player.sendMessage(color("&7\u2022 Item: &f" + rec.amount + "x " + friendlyItemName(rec.item)));
        if (rec.item.hasItemMeta()) {
            ItemMeta meta = rec.item.getItemMeta();
            if (meta != null && meta.hasEnchants()) {
                List<String> ench = new ArrayList<>();
                for (Map.Entry<Enchantment, Integer> e : meta.getEnchants().entrySet()) {
                    String enchName = e.getKey().getName();
                    if (enchName != null) {
                        ench.add(enchName.toLowerCase(Locale.ROOT).replace('_', ' ') + " " + e.getValue());
                    }
                }
                player.sendMessage(color("&7\u2022 Enchants: &d" + String.join(", ", ench)));
            }
            if (meta != null && meta.hasLore() && meta.getLore() != null) {
                for (String l : meta.getLore()) {
                    player.sendMessage(color("  &8| &7" + ChatColor.stripColor(l)));
                }
            }
        }
        player.sendMessage(color("&7\u2022 Price: " + describePrices(rec) + " &8| &7Stock: &e" + stock));
        if (rec.buyPrice > 0 && rec.sellPrice > 0) {
            player.sendMessage(color("&7Right-Click sign to &aBuy&7, Left-Click sign to &eSell&7."));
        } else if (rec.buyPrice > 0) {
            player.sendMessage(color("&7Right-Click sign to &aBuy&7."));
        } else {
            player.sendMessage(color("&7Click sign to &eSell&7."));
        }
        player.sendMessage(color("&8&m-----------------------------------------------------"));
    }

    // -------------------- Protection & Cleanup Events --------------------

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        OfflineSummary sum = pendingSummaries.remove(p.getUniqueId());
        if (sum == null) return;
        saveData();
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!p.isOnline()) return;
            if (sum.itemsSold > 0) {
                p.sendMessage(color("&8[&6Player Shop&8] &aWhile you were away, your shops sold &e"
                    + sum.itemsSold + " &aitem(s) for &e+" + formatMoney(sum.earned) + "&a!"));
            }
            if (sum.itemsBought > 0) {
                p.sendMessage(color("&8[&6Player Shop&8] &eWhile you were away, your shops bought &e"
                    + sum.itemsBought + " &eitem(s) for &c-" + formatMoney(sum.spent) + "&e."));
            }
        }, 50L);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        Player player = event.getPlayer();
        boolean isAdmin = player.hasPermission("grandlandplayershop.admin");

        String loc = locKey(block.getLocation());
        // Case 1: Breaking a shop sign
        ShopRecord signShop = shops.get(loc);
        if (signShop != null) {
            if (!signShop.owner.equals(player.getUniqueId()) && !isAdmin) {
                event.setCancelled(true);
                player.sendMessage(color("&8[&6Player Shop&8] &cOnly &e" + signShop.ownerName + " &cor an Admin can break this shop sign."));
                return;
            }
            removeShop(loc);
            player.sendMessage(color("&8[&6Player Shop&8] &eShop removed."));
            return;
        }

        // Case 2: Breaking a shop chest (either half of a double chest)
        ShopRecord chestShop = findShopForChestBlock(block);
        if (chestShop != null) {
            if (!chestShop.owner.equals(player.getUniqueId()) && !isAdmin) {
                event.setCancelled(true);
                player.sendMessage(color("&8[&6Player Shop&8] &cOnly &e" + chestShop.ownerName + " &cor an Admin can break this shop chest."));
                return;
            }
            String sKey = locKey(chestShop.world, chestShop.signX, chestShop.signY, chestShop.signZ);
            removeShop(sKey);
            player.sendMessage(color("&8[&6Player Shop&8] &eShop removed."));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        event.blockList().removeIf(this::isProtectedShopBlock);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        event.blockList().removeIf(this::isProtectedShopBlock);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onHopperMove(InventoryMoveItemEvent event) {
        if (blockHopperExtract) {
            InventoryHolder src = event.getSource().getHolder();
            if (findShopForHolder(src) != null) {
                event.setCancelled(true);
                return;
            }
        }
        // Refresh shop sign 1 tick after a hopper restocks a shop chest
        ShopRecord destShop = findShopForHolder(event.getDestination().getHolder());
        if (destShop != null) {
            Bukkit.getScheduler().runTask(this, () -> refreshShopSign(destShop));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onShopContainerOpen(InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player p)) return;
        ShopRecord rec = findShopForHolder(event.getInventory().getHolder());
        if (rec == null) return;
        if (!rec.owner.equals(p.getUniqueId()) && !p.hasPermission("grandlandplayershop.admin")) {
            event.setCancelled(true);
            p.sendMessage(color("&8[&6Player Shop&8] &cThis shop chest belongs to &e" + rec.ownerName + "&c! Click the &e[Shop] &csign to trade."));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAdjacentChestPlace(BlockPlaceEvent event) {
        Block placed = event.getBlockPlaced();
        Material mat = placed.getType();
        if (mat != Material.CHEST && mat != Material.TRAPPED_CHEST) return;
        Player p = event.getPlayer();
        boolean isAdmin = p.hasPermission("grandlandplayershop.admin");
        BlockFace[] faces = { BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST };
        for (BlockFace face : faces) {
            Block adj = placed.getRelative(face);
            if (adj.getType() != mat) continue;
            ShopRecord existing = findShopForChestBlock(adj);
            if (existing == null) continue;
            if (!existing.owner.equals(p.getUniqueId()) && !isAdmin) {
                event.setCancelled(true);
                p.sendMessage(color("&8[&6Player Shop&8] &cYou cannot place a chest adjacent to &e" + existing.ownerName + "'s &cshop chest!"));
                return;
            }
            final String sKey = locKey(existing.world, existing.signX, existing.signY, existing.signZ);
            Bukkit.getScheduler().runTask(this, () -> indexChestHalves(placed, sKey));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClose(InventoryCloseEvent event) {
        ShopRecord rec = findShopForHolder(event.getInventory().getHolder());
        if (rec != null) {
            refreshShopSign(rec);
            if (rec.browseMode) {
                refreshOpenBrowseGuis(rec);
            }
        }
    }

    // -------------------- Browse Shop Virtual GUI --------------------

    private void openBrowseGui(Player player, ShopRecord rec, Block signBlock, Block chestBlock, Chest chest) {
        Inventory chestInv = chest.getInventory();
        int size = chestInv.getSize();
        String title = color("&6" + rec.ownerName + "'s Shop &8(" + shortMoney(rec.buyPrice) + " ea)");
        BrowseHolder holder = new BrowseHolder(rec, signBlock, chestBlock, rec.buyPrice);
        Inventory gui = Bukkit.createInventory(holder, size, title);
        holder.gui = gui;
        populateBrowseGui(gui, chestInv, rec);
        player.openInventory(gui);
    }

    private void populateBrowseGui(Inventory gui, Inventory chestInv, ShopRecord rec) {
        gui.clear();
        int size = Math.min(gui.getSize(), chestInv.getSize());
        String priceHint = color("&aClick to buy 1x for &e" + formatMoney(rec.buyPrice));
        String divider = color("&8&m--------------------");
        for (int i = 0; i < size; i++) {
            ItemStack real = chestInv.getItem(i);
            if (real == null || real.getType() == Material.AIR) continue;
            ItemStack display = real.clone();
            ItemMeta meta = display.getItemMeta();
            if (meta != null) {
                List<String> lore = meta.hasLore() && meta.getLore() != null
                    ? new ArrayList<>(meta.getLore())
                    : new ArrayList<>();
                lore.add(divider);
                lore.add(priceHint);
                meta.setLore(lore);
                display.setItemMeta(meta);
            }
            gui.setItem(i, display);
        }
    }

    private void refreshOpenBrowseGuis(ShopRecord rec) {
        Block chestBlock = getShopChestBlock(rec);
        if (chestBlock == null || !(chestBlock.getState() instanceof Chest chest)) return;
        Inventory chestInv = chest.getInventory();
        for (Player p : Bukkit.getOnlinePlayers()) {
            Inventory top = p.getOpenInventory().getTopInventory();
            if (top != null && top.getHolder() instanceof BrowseHolder bh && bh.rec == rec) {
                populateBrowseGui(top, chestInv, rec);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBrowseGuiClick(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof BrowseHolder bh)) return;

        // Always cancel to prevent taking/moving/duping items out of the browse GUI
        event.setCancelled(true);

        if (!(event.getWhoClicked() instanceof Player buyer)) return;
        if (event.getClickedInventory() != top) return;

        int slot = event.getSlot();
        if (slot < 0 || slot >= top.getSize()) return;
        if (top.getItem(slot) == null || top.getItem(slot).getType() == Material.AIR) return;

        ShopRecord rec = bh.rec;
        if (rec.owner.equals(buyer.getUniqueId())) {
            buyer.sendMessage(color("&8[&6Player Shop&8] &7Preview mode — you own this shop! Open the chest directly to add or remove items."));
            return;
        }

        if (!buyer.hasPermission("grandlandplayershop.use") && !buyer.hasPermission("grandlandplayershop.admin")) {
            buyer.sendMessage(color("&cYou don't have permission to use player shops."));
            return;
        }

        Block chestBlock = getShopChestBlock(rec);
        if (chestBlock == null || !(chestBlock.getState() instanceof Chest chest)) {
            buyer.sendMessage(color("&8[&6Player Shop&8] &cThe chest for this shop is missing!"));
            buyer.closeInventory();
            return;
        }

        if (rec.buyPrice <= 0.0 || Double.compare(rec.buyPrice, bh.expectedBuyPrice) != 0) {
            buyer.playSound(buyer.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 0.8f, 0.8f);
            if (rec.buyPrice <= 0.0) {
                buyer.sendMessage(color("&8[&6Player Shop&8] &cThis shop is no longer selling items."));
                buyer.closeInventory();
            } else {
                buyer.sendMessage(color("&8[&6Player Shop&8] &ePrice changed to &f" + formatMoney(rec.buyPrice)
                    + " &ewhile you were browsing — refreshed GUI (no charge made)!"));
                openBrowseGui(buyer, rec, bh.signBlock, chestBlock, chest);
            }
            return;
        }

        Inventory chestInv = chest.getInventory();
        if (slot >= chestInv.getSize()) return;
        ItemStack real = chestInv.getItem(slot);
        if (real == null || real.getType() == Material.AIR) {
            buyer.sendMessage(color("&8[&6Player Shop&8] &cThat item was just sold!"));
            populateBrowseGui(top, chestInv, rec);
            return;
        }

        ItemStack purchased = real.clone();
        purchased.setAmount(1);

        if (!hasSpaceFor(buyer.getInventory(), purchased, 1)) {
            buyer.sendMessage(color("&8[&6Player Shop&8] &cYour inventory is full!"));
            return;
        }

        if (!economy.has(buyer, rec.buyPrice)) {
            buyer.sendMessage(color("&8[&6Player Shop&8] &cYou need &e" + formatMoney(rec.buyPrice) + " &cto buy this."));
            return;
        }

        EconomyResponse withdraw = economy.withdrawPlayer(buyer, rec.buyPrice);
        if (!withdraw.transactionSuccess()) {
            buyer.sendMessage(color("&cPayment failed: " + withdraw.errorMessage));
            return;
        }

        double ownerGets = round2(rec.buyPrice * (1.0 - shopTax));
        OfflinePlayer owner = Bukkit.getOfflinePlayer(rec.owner);
        EconomyResponse deposit = economy.depositPlayer(owner, ownerGets);
        if (!deposit.transactionSuccess()) {
            economy.depositPlayer(buyer, rec.buyPrice);
            buyer.sendMessage(color("&cTransaction failed — your payment was refunded."));
            return;
        }

        // Remove 1 of that exact slot from the real chest
        if (real.getAmount() <= 1) {
            chestInv.setItem(slot, null);
        } else {
            real.setAmount(real.getAmount() - 1);
            chestInv.setItem(slot, real);
        }

        giveItems(buyer, purchased, 1);

        rec.totalTrades++;
        rec.totalVolume = round2(rec.totalVolume + rec.buyPrice);
        saveData();
        refreshShopSign(rec);
        refreshOpenBrowseGuis(rec);

        buyer.playSound(buyer.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.7f, 1.3f);
        buyer.sendMessage(color("&8[&6Player Shop&8] &aBought &e1x " + friendlyItemName(purchased)
            + " &afrom &e" + rec.ownerName + " &afor &e" + formatMoney(rec.buyPrice) + "&a."));

        boolean reported = recordActivityReport(
            rec.owner, rec.ownerName, "pshop", "sale", buyer.getName(),
            friendlyItemName(purchased), 1, ownerGets, rec.buyPrice, Math.max(0.0, round2(rec.buyPrice - ownerGets)),
            "Browse Shop @ " + rec.world + " (" + rec.signX + ", " + rec.signY + ", " + rec.signZ + ")"
        );
        notifyOwner(rec.owner, "&8[&6Player Shop&8] &e" + buyer.getName() + " &abought &e1x "
            + friendlyItemName(purchased) + " &afor &e+" + formatMoney(ownerGets) + "&a!", ownerGets, 1, true, !reported);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBrowseGuiDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof BrowseHolder) {
            event.setCancelled(true);
        }
    }

    private ShopRecord findShopForHolder(InventoryHolder holder) {
        if (holder instanceof Chest c) {
            return findShopForChestBlock(c.getBlock());
        } else if (holder instanceof DoubleChest dc) {
            if (dc.getLeftSide() instanceof Chest left) {
                ShopRecord r = findShopForChestBlock(left.getBlock());
                if (r != null) return r;
            }
            if (dc.getRightSide() instanceof Chest right) {
                return findShopForChestBlock(right.getBlock());
            }
        }
        return null;
    }

    private void refreshShopSign(ShopRecord rec) {
        World w = Bukkit.getWorld(rec.world);
        if (w == null) return;
        Block signBlock = w.getBlockAt(rec.signX, rec.signY, rec.signZ);
        Block chestBlock = w.getBlockAt(rec.chestX, rec.chestY, rec.chestZ);
        refreshSign(signBlock, rec, chestBlock);
    }

    private boolean isProtectedShopBlock(Block b) {
        String key = locKey(b.getLocation());
        if (shops.containsKey(key)) return true;
        return findShopForChestBlock(b) != null;
    }

    // -------------------- Commands --------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("reload")) {
            if (!sender.hasPermission("grandlandplayershop.admin")) {
                sender.sendMessage(color("&cNo permission."));
                return true;
            }
            loadSettings();
            sender.sendMessage(color("&8[&6Player Shop&8] &aReloaded config (tax=" + Math.round(shopTax * 100) + "%)."));
            return true;
        }
        if (sub.equals("rentprice") && sender instanceof Player p) {
            if (!p.hasPermission("grandlandplayershop.admin")) {
                p.sendMessage(color("&cNo permission."));
                return true;
            }
            RentCalc calc = calculateStallRent(p.getLocation());
            if (calc == null) {
                p.sendMessage(color("&8[&6Market Rent&8] &cStand inside a GriefDefender stall claim to preview its auto rent."));
                return true;
            }
            p.sendMessage(color("&8[&6Market Rent&8] &aAuto Rent: &e" + formatMoney(calc.dailyRent) + "/day"));
            p.sendMessage(color("&7• Size: &f" + calc.area + " blocks \u00d7 " + formatMoney(marketRentPerBlock) + " = &e" + formatMoney(calc.sizeCost)));
            p.sendMessage(color("&7• Spawn Proximity: &f" + (int) Math.round(calc.distance) + "m from spawn = &e+" + formatMoney(calc.proxBonus)));
            p.sendMessage(color("&7• Place a sign inside with Line 1: &f[gd] &7and Line 2: &frent auto 1 7"));
            return true;
        }
        if (sub.equals("info") && sender instanceof Player p) {
            Block target = p.getTargetBlockExact(6);
            if (target == null || !shops.containsKey(locKey(target.getLocation()))) {
                p.sendMessage(color("&8[&6Player Shop&8] &cLook directly at a [Shop] sign within 6 blocks."));
                return true;
            }
            ShopRecord rec = shops.get(locKey(target.getLocation()));
            Block chestBlock = getShopChestBlock(rec);
            if (rec.browseMode) {
                p.sendMessage(color("&8[&6Browse Shop&8] &7Owned by &e" + rec.ownerName + " &8| &a" + formatMoney(rec.buyPrice) + " &7each. Right-Click sign to browse all items!"));
            } else if (chestBlock != null && chestBlock.getState() instanceof Chest chest && rec.item != null) {
                sendShopPreview(p, rec, chest.getInventory());
            } else {
                p.sendMessage(color("&8[&6Player Shop&8] &eUnbound shop owned by " + rec.ownerName + "."));
            }
            return true;
        }
        if (sub.equals("price") && sender instanceof Player p) {
            if (args.length < 2) {
                p.sendMessage(color("&8[&6Player Shop&8] &eUsage: /pshop price <50 | B 50 | S 25 | B 50 : S 25>"));
                return true;
            }
            Block target = p.getTargetBlockExact(6);
            if (target == null || !shops.containsKey(locKey(target.getLocation()))) {
                p.sendMessage(color("&8[&6Player Shop&8] &cLook directly at your [Shop] sign within 6 blocks."));
                return true;
            }
            ShopRecord rec = shops.get(locKey(target.getLocation()));
            if (!rec.owner.equals(p.getUniqueId()) && !p.hasPermission("grandlandplayershop.admin")) {
                p.sendMessage(color("&8[&6Player Shop&8] &cOnly the shop owner can edit this shop."));
                return true;
            }
            String priceSpec = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
            double[] parsed = parsePrices(priceSpec);
            if (parsed == null || (parsed[0] <= 0.0 && parsed[1] <= 0.0)) {
                p.sendMessage(color("&8[&6Player Shop&8] &cInvalid price format. Examples: &e50&c, &eB 50&c, &eS 25&c, &eB 50 : S 25"));
                return true;
            }
            if (rec.browseMode) {
                if (parsed[0] <= 0.0) {
                    p.sendMessage(color("&8[&6Player Shop&8] &cBrowse Shops require a positive Buy price (e.g. &e/pshop price 500&c)."));
                    return true;
                }
                parsed[1] = -1.0;
            }
            boolean buyChanged = Double.compare(rec.buyPrice, parsed[0]) != 0;
            rec.buyPrice = parsed[0];
            rec.sellPrice = parsed[1];
            saveData();
            Block chestBlock = getShopChestBlock(rec);
            if (chestBlock != null) refreshSign(target, rec, chestBlock);
            if (rec.browseMode && buyChanged) {
                for (Player viewer : Bukkit.getOnlinePlayers()) {
                    Inventory top = viewer.getOpenInventory().getTopInventory();
                    if (top != null && top.getHolder() instanceof BrowseHolder bh && bh.rec == rec) {
                        viewer.closeInventory();
                        viewer.sendMessage(color("&8[&6Player Shop&8] &eThe owner updated this Browse Shop's price to &f" + formatMoney(rec.buyPrice) + "&e."));
                    }
                }
            }
            p.sendMessage(color("&8[&6Player Shop&8] &aUpdated shop price to " + describePrices(rec) + "&a!"));
            return true;
        }
        if (sub.equals("amount") && sender instanceof Player p) {
            if (args.length < 2) {
                p.sendMessage(color("&8[&6Player Shop&8] &eUsage: /pshop amount <1-64>"));
                return true;
            }
            Block target = p.getTargetBlockExact(6);
            if (target == null || !shops.containsKey(locKey(target.getLocation()))) {
                p.sendMessage(color("&8[&6Player Shop&8] &cLook directly at your [Shop] sign within 6 blocks."));
                return true;
            }
            ShopRecord rec = shops.get(locKey(target.getLocation()));
            if (!rec.owner.equals(p.getUniqueId()) && !p.hasPermission("grandlandplayershop.admin")) {
                p.sendMessage(color("&8[&6Player Shop&8] &cOnly the shop owner can edit this shop."));
                return true;
            }
            int qty;
            try {
                qty = Integer.parseInt(args[1].trim());
            } catch (NumberFormatException ex) {
                p.sendMessage(color("&8[&6Player Shop&8] &cAmount must be a number between 1 and 64."));
                return true;
            }
            if (qty < 1 || qty > 64) {
                p.sendMessage(color("&8[&6Player Shop&8] &cAmount must be between 1 and 64."));
                return true;
            }
            rec.amount = qty;
            saveData();
            Block chestBlock = getShopChestBlock(rec);
            if (chestBlock != null) refreshSign(target, rec, chestBlock);
            p.sendMessage(color("&8[&6Player Shop&8] &aUpdated shop quantity to &e" + qty + "&a!"));
            return true;
        }
        if (sub.equals("list") && sender instanceof Player p) {
            List<ShopRecord> mine = new ArrayList<>();
            for (ShopRecord r : shops.values()) {
                if (r.owner.equals(p.getUniqueId())) mine.add(r);
            }
            if (mine.isEmpty()) {
                p.sendMessage(color("&8[&6Player Shop&8] &7You don't have any chest shops yet."));
                return true;
            }
            p.sendMessage(color("&6&lYour Chest Shops &7(" + mine.size() + "):"));
            int i = 1;
            for (ShopRecord r : mine) {
                String item = r.browseMode ? "Browse Shop (Any Item)" : (r.item != null ? (r.amount + "x " + friendlyItemName(r.item)) : "Unbound");
                p.sendMessage(color("&7" + (i++) + ". &e" + item + " &7(" + describePrices(r) + ") &8@ " + r.world + " (" + r.signX + ", " + r.signY + ", " + r.signZ + ")"));
            }
            return true;
        }

        sender.sendMessage(color("&8&m-----------------------------------------------------"));
        sender.sendMessage(color("&6&lGrand Land Player Chest Shops &7(Merchant+ to create, anyone can buy/sell)"));
        sender.sendMessage(color("&7Place a &eWall Sign &7on any single or double chest (works in claims & rented stalls!):"));
        sender.sendMessage(color("&7  Line 1: &e[Shop]"));
        sender.sendMessage(color("&7  Line 2: &e<amount> &7(e.g. &f1&7, &f16&7, &f64&7, or &fany &7for a Browse Shop!)"));
        sender.sendMessage(color("&7  Line 3: &e<price> &7(e.g. &f50&7, &fB 50&7, &fS 25&7, or &fB 50 : S 25&7)"));
        sender.sendMessage(color("&7  Line 4: &8(leave blank — auto-detects item in chest or click with item!)"));
        sender.sendMessage(color("&7\u2022 &aRight-Click &7sign to Buy &8| &eLeft-Click &7to Sell &8| &bShift+Right-Click &7to Preview item"));
        sender.sendMessage(color("&7\u2022 &e/pshop list &7— List your chest shops &8| &e/pshop info &7— Inspect looked-at sign"));
        sender.sendMessage(color("&7\u2022 &e/pshop price <price> &7/ &e/pshop amount <1-64> &7— Edit looked-at shop without breaking it"));
        sender.sendMessage(color("&8&m-----------------------------------------------------"));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> opts = new ArrayList<>(Arrays.asList("help", "info", "list", "price", "amount"));
            if (sender.hasPermission("grandlandplayershop.admin")) {
                opts.add("rentprice");
                opts.add("reload");
            }
            String pre = args[0].toLowerCase(Locale.ROOT);
            opts.removeIf(s -> !s.startsWith(pre));
            return opts;
        }
        return Collections.emptyList();
    }

    // -------------------- Chest, Sign & Inventory Helpers --------------------

    private static Block getAttachedChestBlock(Block signBlock) {
        BlockData data = signBlock.getBlockData();
        if (!(data instanceof WallSign wallSign)) return null;
        BlockFace attachedFace = wallSign.getFacing().getOppositeFace();
        Block attached = signBlock.getRelative(attachedFace);
        return (attached.getType() == Material.CHEST || attached.getType() == Material.TRAPPED_CHEST) ? attached : null;
    }

    private Block getShopChestBlock(ShopRecord rec) {
        World w = Bukkit.getWorld(rec.world);
        if (w == null) return null;
        return w.getBlockAt(rec.chestX, rec.chestY, rec.chestZ);
    }

    private ShopRecord findShopForChestBlock(Block chestBlock) {
        String direct = chestToSign.get(locKey(chestBlock.getLocation()));
        if (direct != null) return shops.get(direct);

        if (chestBlock.getState() instanceof Chest chest) {
            InventoryHolder holder = chest.getInventory().getHolder();
            if (holder instanceof DoubleChest dc) {
                if (dc.getLeftSide() instanceof Chest l) {
                    String k = chestToSign.get(locKey(l.getBlock().getLocation()));
                    if (k != null) return shops.get(k);
                }
                if (dc.getRightSide() instanceof Chest r) {
                    String k = chestToSign.get(locKey(r.getBlock().getLocation()));
                    if (k != null) return shops.get(k);
                }
            }
        }
        return null;
    }

    private void indexChestHalves(Block chestBlock, String signKey) {
        chestToSign.put(locKey(chestBlock.getLocation()), signKey);
        if (chestBlock.getState() instanceof Chest chest) {
            InventoryHolder holder = chest.getInventory().getHolder();
            if (holder instanceof DoubleChest dc) {
                if (dc.getLeftSide() instanceof Chest l) chestToSign.put(locKey(l.getBlock().getLocation()), signKey);
                if (dc.getRightSide() instanceof Chest r) chestToSign.put(locKey(r.getBlock().getLocation()), signKey);
            }
        }
    }

    private void removeShop(String signKey) {
        shops.remove(signKey);
        chestToSign.values().removeIf(v -> v.equals(signKey));
        saveData();
    }

    private void refreshSign(Block signBlock, ShopRecord rec, Block chestBlock) {
        if (!(signBlock.getState() instanceof Sign sign)) return;
        String[] lines = formatSignLines(rec, chestBlock);
        for (int i = 0; i < 4; i++) {
            sign.setLine(i, lines[i]);
        }
        sign.update(true, false);
    }

    private String[] formatSignLines(ShopRecord rec, Block chestBlock) {
        if (rec.browseMode) {
            int totalItems = 0;
            if (chestBlock != null && chestBlock.getState() instanceof Chest c) {
                for (ItemStack it : c.getInventory().getContents()) {
                    if (it != null && it.getType() != Material.AIR) totalItems += it.getAmount();
                }
            }
            String l1 = color(totalItems == 0 ? "&c[Out of Stock]" : "&2[Browse Shop]");
            String l2 = color("&f" + rec.ownerName);
            String l3 = color("&aBuy " + shortMoney(rec.buyPrice) + " ea");
            String l4 = color(totalItems == 0 ? "&7(Empty)" : ("&b" + totalItems + " item" + (totalItems == 1 ? "" : "s")));
            return new String[]{ l1, l2, l3, l4 };
        }
        boolean outOfStock = false;
        if (rec.item != null && rec.buyPrice > 0.0 && chestBlock != null && chestBlock.getState() instanceof Chest c) {
            outOfStock = countMatching(c.getInventory(), rec.item) < rec.amount;
        }
        String l1 = color(outOfStock ? "&c[Out of Stock]" : "&2[Shop]");
        String l2 = color("&f" + rec.ownerName);
        String l3;
        if (rec.buyPrice > 0 && rec.sellPrice > 0) {
            l3 = color("&aB " + shortMoney(rec.buyPrice) + " &8| &eS " + shortMoney(rec.sellPrice));
        } else if (rec.buyPrice > 0) {
            l3 = color("&aBuy " + shortMoney(rec.buyPrice));
        } else {
            l3 = color("&eSell " + shortMoney(rec.sellPrice));
        }
        String itemLabel = rec.item == null ? "&7(Click w/ Item)" : ("&b" + rec.amount + "x " + truncate(friendlyItemName(rec.item), 13));
        return new String[]{ l1, l2, l3, color(itemLabel) };
    }

    private String describePrices(ShopRecord rec) {
        if (rec.buyPrice > 0 && rec.sellPrice > 0) {
            return color("&aBuy " + formatMoney(rec.buyPrice) + " &8| &eSell " + formatMoney(rec.sellPrice));
        } else if (rec.buyPrice > 0) {
            return color("&aBuy " + formatMoney(rec.buyPrice));
        }
        return color("&eSell " + formatMoney(rec.sellPrice));
    }

    private static int countMatching(Inventory inv, ItemStack template) {
        int total = 0;
        for (ItemStack it : inv.getContents()) {
            if (it != null && it.isSimilar(template)) {
                total += it.getAmount();
            }
        }
        return total;
    }

    private static boolean hasSpaceFor(Inventory inv, ItemStack template, int amount) {
        int maxStack = template.getMaxStackSize();
        int remaining = amount;
        for (ItemStack it : inv.getStorageContents()) {
            if (it == null || it.getType() == Material.AIR) {
                remaining -= maxStack;
            } else if (it.isSimilar(template)) {
                remaining -= Math.max(0, maxStack - it.getAmount());
            }
            if (remaining <= 0) return true;
        }
        return false;
    }

    private static void removeMatching(Inventory inv, ItemStack template, int amount) {
        int remaining = amount;
        for (int i = 0; i < inv.getSize() && remaining > 0; i++) {
            ItemStack it = inv.getItem(i);
            if (it != null && it.isSimilar(template)) {
                int take = Math.min(remaining, it.getAmount());
                if (take >= it.getAmount()) {
                    inv.setItem(i, null);
                } else {
                    it.setAmount(it.getAmount() - take);
                    inv.setItem(i, it);
                }
                remaining -= take;
            }
        }
    }

    private static void addItems(Inventory inv, ItemStack template, int amount) {
        int maxStack = template.getMaxStackSize();
        int remaining = amount;
        while (remaining > 0) {
            int give = Math.min(maxStack, remaining);
            ItemStack stack = template.clone();
            stack.setAmount(give);
            inv.addItem(stack);
            remaining -= give;
        }
    }

    private static void giveItems(Player player, ItemStack template, int amount) {
        int maxStack = template.getMaxStackSize();
        int remaining = amount;
        while (remaining > 0) {
            int give = Math.min(maxStack, remaining);
            ItemStack stack = template.clone();
            stack.setAmount(give);
            Map<Integer, ItemStack> overflow = player.getInventory().addItem(stack);
            for (ItemStack left : overflow.values()) {
                player.getWorld().dropItemNaturally(player.getLocation(), left);
            }
            remaining -= give;
        }
    }

    // -------------------- Persistence --------------------

    private void loadData() {
        shops.clear();
        chestToSign.clear();
        pendingSummaries.clear();
        if (!dataFile.exists()) return;

        YamlConfiguration yml = YamlConfiguration.loadConfiguration(dataFile);
        ConfigurationSection sec = yml.getConfigurationSection("shops");
        if (sec != null) {
            for (String key : sec.getKeys(false)) {
                ConfigurationSection c = sec.getConfigurationSection(key);
                if (c == null) continue;
                try {
                    ShopRecord rec = new ShopRecord(
                        c.getString("world", "world"),
                        c.getInt("sign-x"), c.getInt("sign-y"), c.getInt("sign-z"),
                        c.getInt("chest-x"), c.getInt("chest-y"), c.getInt("chest-z"),
                        UUID.fromString(c.getString("owner", "")),
                        c.getString("owner-name", "Unknown"),
                        c.getInt("amount", 1),
                        c.getDouble("buy-price", -1.0),
                        c.getDouble("sell-price", -1.0),
                        c.getItemStack("item"),
                        c.getBoolean("browse-mode", false)
                    );
                    rec.totalTrades = c.getLong("total-trades", 0L);
                    rec.totalVolume = c.getDouble("total-volume", 0.0);
                    shops.put(key, rec);
                    chestToSign.put(locKey(rec.world, rec.chestX, rec.chestY, rec.chestZ), key);
                } catch (Exception e) {
                    getLogger().warning("Skipping malformed shop '" + key + "': " + e.getMessage());
                }
            }
        }

        ConfigurationSection sumSec = yml.getConfigurationSection("pending-summaries");
        if (sumSec != null) {
            for (String u : sumSec.getKeys(false)) {
                ConfigurationSection s = sumSec.getConfigurationSection(u);
                if (s == null) continue;
                try {
                    OfflineSummary os = new OfflineSummary();
                    os.earned = s.getDouble("earned", 0.0);
                    os.spent = s.getDouble("spent", 0.0);
                    os.itemsSold = s.getInt("items-sold", 0);
                    os.itemsBought = s.getInt("items-bought", 0);
                    pendingSummaries.put(UUID.fromString(u), os);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void saveData() {
        YamlConfiguration yml = new YamlConfiguration();
        for (Map.Entry<String, ShopRecord> entry : shops.entrySet()) {
            String base = "shops." + entry.getKey() + ".";
            ShopRecord r = entry.getValue();
            yml.set(base + "world", r.world);
            yml.set(base + "sign-x", r.signX);
            yml.set(base + "sign-y", r.signY);
            yml.set(base + "sign-z", r.signZ);
            yml.set(base + "chest-x", r.chestX);
            yml.set(base + "chest-y", r.chestY);
            yml.set(base + "chest-z", r.chestZ);
            yml.set(base + "owner", r.owner.toString());
            yml.set(base + "owner-name", r.ownerName);
            yml.set(base + "amount", r.amount);
            yml.set(base + "buy-price", r.buyPrice);
            yml.set(base + "sell-price", r.sellPrice);
            yml.set(base + "browse-mode", r.browseMode);
            yml.set(base + "item", r.item);
            yml.set(base + "total-trades", r.totalTrades);
            yml.set(base + "total-volume", r.totalVolume);
        }
        for (Map.Entry<UUID, OfflineSummary> entry : pendingSummaries.entrySet()) {
            String base = "pending-summaries." + entry.getKey() + ".";
            OfflineSummary os = entry.getValue();
            yml.set(base + "earned", os.earned);
            yml.set(base + "spent", os.spent);
            yml.set(base + "items-sold", os.itemsSold);
            yml.set(base + "items-bought", os.itemsBought);
        }
        try {
            if (!getDataFolder().exists()) getDataFolder().mkdirs();
            yml.save(dataFile);
        } catch (IOException e) {
            getLogger().severe("Failed to save shops.yml: " + e.getMessage());
        }
    }

    // -------------------- Formatting Utilities --------------------

    private static double[] parsePrices(String priceStr) {
        double buyPrice = -1.0;
        double sellPrice = -1.0;
        Matcher mPlain = PLAIN_NUM.matcher(priceStr.trim());
        if (mPlain.matches()) {
            buyPrice = parsePositive(mPlain.group(1));
        } else {
            Matcher mb = BUY_PAT.matcher(priceStr);
            if (mb.find()) buyPrice = parsePositive(mb.group(1));
            Matcher ms = SELL_PAT.matcher(priceStr);
            if (ms.find()) sellPrice = parsePositive(ms.group(1));
        }
        return new double[]{ buyPrice, sellPrice };
    }

    private static double parsePositive(String s) {
        try {
            String clean = s.replace(",", "").replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
            double mult = 1.0;
            if (clean.endsWith("k")) {
                mult = 1_000.0;
                clean = clean.substring(0, clean.length() - 1);
            } else if (clean.endsWith("m")) {
                mult = 1_000_000.0;
                clean = clean.substring(0, clean.length() - 1);
            }
            double v = Double.parseDouble(clean) * mult;
            return v >= 0.01 && v <= 100_000_000.0 && Double.isFinite(v) ? round2(v) : -1.0;
        } catch (NumberFormatException e) {
            return -1.0;
        }
    }

    private static String friendlyItemName(ItemStack item) {
        if (item.hasItemMeta()) {
            ItemMeta meta = item.getItemMeta();
            if (meta != null && meta.hasDisplayName()) {
                return ChatColor.stripColor(meta.getDisplayName());
            }
        }
        String raw = item.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ');
        String[] parts = raw.split(" ");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(parts[i].charAt(0))).append(parts[i].substring(1));
        }
        return sb.toString();
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "\u2026";
    }

    private String formatMoney(double amount) {
        return currencySymbol + String.format(Locale.US, "%,.2f", amount);
    }

    private String shortMoney(double amount) {
        if (amount == Math.floor(amount)) {
            return currencySymbol + String.format(Locale.US, "%,.0f", amount);
        }
        return currencySymbol + String.format(Locale.US, "%,.2f", amount);
    }

    private static String locKey(Location loc) {
        return locKey(loc.getWorld().getName(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
    }

    private static String locKey(String world, int x, int y, int z) {
        return world + "_" + x + "_" + y + "_" + z;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s);
    }

    private static final class ShopRecord {
        final String world;
        final int signX, signY, signZ;
        final int chestX, chestY, chestZ;
        final UUID owner;
        final String ownerName;
        int amount;
        double buyPrice;
        double sellPrice;
        final boolean browseMode;
        ItemStack item;
        long totalTrades;
        double totalVolume;

        ShopRecord(String world, int signX, int signY, int signZ, int chestX, int chestY, int chestZ,
                   UUID owner, String ownerName, int amount, double buyPrice, double sellPrice, ItemStack item, boolean browseMode) {
            this.world = world;
            this.signX = signX;
            this.signY = signY;
            this.signZ = signZ;
            this.chestX = chestX;
            this.chestY = chestY;
            this.chestZ = chestZ;
            this.owner = owner;
            this.ownerName = ownerName;
            this.amount = amount;
            this.buyPrice = buyPrice;
            this.sellPrice = sellPrice;
            this.item = item;
            this.browseMode = browseMode;
        }
    }

    private static final class BrowseHolder implements InventoryHolder {
        final ShopRecord rec;
        final Block signBlock;
        final Block chestBlock;
        final double expectedBuyPrice;
        Inventory gui;

        BrowseHolder(ShopRecord rec, Block signBlock, Block chestBlock, double expectedBuyPrice) {
            this.rec = rec;
            this.signBlock = signBlock;
            this.chestBlock = chestBlock;
            this.expectedBuyPrice = expectedBuyPrice;
        }

        @Override
        public Inventory getInventory() {
            return gui;
        }
    }

    private static final class RentCalc {
        final int area;
        final double distance;
        final double sizeCost;
        final double proxBonus;
        final int dailyRent;

        RentCalc(int area, double distance, double sizeCost, double proxBonus, int dailyRent) {
            this.area = area;
            this.distance = distance;
            this.sizeCost = sizeCost;
            this.proxBonus = proxBonus;
            this.dailyRent = dailyRent;
        }
    }

    private static final class OfflineSummary {
        double earned;
        double spent;
        int itemsSold;
        int itemsBought;
    }
}
