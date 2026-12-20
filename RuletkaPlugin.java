package pl.twojserwer.ruletka;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Ruletka - /ruleta
 * Cala logika w jednej klasie.
 */
public class RuletkaPlugin extends JavaPlugin implements Listener {

    // ------------------------------------------------------------------
    //  Typy pomocnicze
    // ------------------------------------------------------------------

    private enum Choice {
        RED(11, Material.RED_STAINED_GLASS_PANE, "red", "&c&lCZERWONE", 2, 7),
        GREEN(13, Material.LIME_STAINED_GLASS_PANE, "green", "&a&lZIELONE", 14, 1),
        BLACK(15, Material.BLACK_STAINED_GLASS_PANE, "black", "&8&lCZARNE", 2, 7);

        final int slot;
        final Material pane;
        final String key;
        final String defName;
        final int defMult;
        final int defWeight;

        Choice(int slot, Material pane, String key, String defName, int defMult, int defWeight) {
            this.slot = slot;
            this.pane = pane;
            this.key = key;
            this.defName = defName;
            this.defMult = defMult;
            this.defWeight = defWeight;
        }
    }

    private static final class ChooseHolder implements InventoryHolder {
        final UUID owner;
        final ItemStack snapshot;
        Inventory inv;
        boolean chosen = false;

        ChooseHolder(UUID owner, ItemStack snapshot) {
            this.owner = owner;
            this.snapshot = snapshot;
        }

        @Override
        public @NotNull Inventory getInventory() {
            return inv;
        }
    }

    private static final class SpinHolder implements InventoryHolder {
        final Spin spin;
        Inventory inv;

        SpinHolder(Spin spin) {
            this.spin = spin;
        }

        @Override
        public @NotNull Inventory getInventory() {
            return inv;
        }
    }

    private static final class Spin {
        final UUID uuid;
        final String playerName;
        final ItemStack bet;      // sklonowana stawka (cala ilosc)
        final String itemName;
        final Choice picked;
        final Choice result;
        final Choice[] tape;
        final int steps;
        SpinHolder holder;
        BukkitTask task;
        boolean finished = false;
        boolean offline = false;

        Spin(UUID uuid, String playerName, ItemStack bet, String itemName,
             Choice picked, Choice result, Choice[] tape, int steps) {
            this.uuid = uuid;
            this.playerName = playerName;
            this.bet = bet;
            this.itemName = itemName;
            this.picked = picked;
            this.result = result;
            this.tape = tape;
            this.steps = steps;
        }
    }

    // ------------------------------------------------------------------
    //  Pola
    // ------------------------------------------------------------------

    private final Set<UUID> busy = new HashSet<>();
    private final Map<UUID, Spin> active = new HashMap<>();
    private final Set<Material> allowed = EnumSet.noneOf(Material.class);
    private final Map<Choice, ItemStack> panes = new EnumMap<>(Choice.class);

    private File pendingFile;
    private YamlConfiguration pending;

    private boolean shuttingDown = false;
    private int steps = 34;
    private int slowdown = 8;

    // ------------------------------------------------------------------
    //  Cykl zycia
    // ------------------------------------------------------------------

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();
        pendingFile = new File(getDataFolder(), "pending.yml");
        pending = YamlConfiguration.loadConfiguration(pendingFile);
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("Ruletka wlaczona. Dozwolonych przedmiotow: " + allowed.size());
    }

    @Override
    public void onDisable() {
        shuttingDown = true;
        // Rozstrzygnij wszystkie trwajace losowania, zeby nikt nie stracil stawki.
        for (Spin s : new ArrayList<>(active.values())) {
            finish(s);
        }
        active.clear();
        busy.clear();
    }

    private void loadSettings() {
        reloadConfig();
        allowed.clear();
        for (String name : getConfig().getStringList("allowed-items")) {
            Material m = Material.matchMaterial(name.trim());
            if (m == null) {
                getLogger().warning("Nieznany material w allowed-items: " + name);
            } else {
                allowed.add(m);
            }
        }
        steps = Math.max(15, Math.min(80, getConfig().getInt("animation.steps", 34)));
        slowdown = Math.max(0, Math.min(20, getConfig().getInt("animation.slowdown", 8)));
        panes.clear();
        for (Choice c : Choice.values()) {
            panes.put(c, item(c.pane, display(c)));
        }
    }

    // ------------------------------------------------------------------
    //  Komendy
    // ------------------------------------------------------------------

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (args.length > 0) {
            String sub = args[0].toLowerCase(Locale.ROOT);
            if (sub.equals("reload")) {
                if (!sender.hasPermission("ruleta.admin")) {
                    msg(sender, "no-permission");
                    return true;
                }
                loadSettings();
                msg(sender, "reloaded");
                return true;
            }
            if (sub.equals("inspect")) {
                if (!sender.hasPermission("ruleta.admin")) {
                    msg(sender, "no-permission");
                    return true;
                }
                if (!(sender instanceof Player inspector)) {
                    msg(sender, "only-player");
                    return true;
                }
                inspect(inspector);
                return true;
            }
        }

        if (!(sender instanceof Player p)) {
            msg(sender, "only-player");
            return true;
        }
        if (!p.hasPermission("ruleta.use")) {
            msg(p, "no-permission");
            return true;
        }
        if (busy.contains(p.getUniqueId())) {
            msg(p, "already-spinning");
            return true;
        }
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand.getType().isAir() || !isAllowed(hand)) {
            msg(p, "invalid-item");
            return true;
        }
        openChoose(p, hand);
        busy.add(p.getUniqueId());
        return true;
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, @NotNull String[] args) {
        if (args.length == 1 && sender.hasPermission("ruleta.admin")) {
            List<String> out = new ArrayList<>();
            for (String s : Arrays.asList("inspect", "reload")) {
                if (s.startsWith(args[0].toLowerCase(Locale.ROOT))) {
                    out.add(s);
                }
            }
            return out;
        }
        return new ArrayList<>();
    }

    // ------------------------------------------------------------------
    //  Rozpoznawanie przedmiotow
    // ------------------------------------------------------------------

    private boolean isAllowed(ItemStack item) {
        return allowed.contains(item.getType()) || isBanknote(item);
    }

    private boolean isBanknote(ItemStack item) {
        if (!getConfig().getBoolean("banknote.enabled", true)) {
            return false;
        }
        String matName = getConfig().getString("banknote.material", "PAPER");
        if (matName != null && !matName.isBlank()) {
            Material m = Material.matchMaterial(matName.trim());
            if (m == null || item.getType() != m) {
                return false;
            }
        }
        String nameContains = getConfig().getString("banknote.name-contains", "");
        String nameRegex = getConfig().getString("banknote.name-regex", "");
        String loreContains = getConfig().getString("banknote.lore-contains", "");
        String pdcKey = getConfig().getString("banknote.pdc-key", "");

        boolean needsMeta = !isBlank(nameContains) || !isBlank(nameRegex)
                || !isBlank(loreContains) || !isBlank(pdcKey);
        ItemMeta meta = item.getItemMeta();
        if (needsMeta && meta == null) {
            return false;
        }
        if (meta == null) {
            return true;
        }

        String plainName = meta.hasDisplayName() ? plain(meta.displayName()) : "";

        if (!isBlank(nameContains)
                && !plainName.toLowerCase(Locale.ROOT).contains(nameContains.toLowerCase(Locale.ROOT))) {
            return false;
        }
        if (!isBlank(nameRegex)) {
            try {
                if (!Pattern.compile(nameRegex).matcher(plainName).find()) {
                    return false;
                }
            } catch (PatternSyntaxException ex) {
                getLogger().warning("Niepoprawny banknote.name-regex: " + ex.getMessage());
                return false;
            }
        }
        if (!isBlank(loreContains)) {
            StringBuilder sb = new StringBuilder();
            List<Component> lore = meta.lore();
            if (lore != null) {
                for (Component line : lore) {
                    sb.append(plain(line)).append('\n');
                }
            }
            if (!sb.toString().toLowerCase(Locale.ROOT).contains(loreContains.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        if (!isBlank(pdcKey)) {
            NamespacedKey key = NamespacedKey.fromString(pdcKey.trim().toLowerCase(Locale.ROOT));
            if (key == null || !meta.getPersistentDataContainer().getKeys().contains(key)) {
                return false;
            }
        }
        return true;
    }

    private String itemName(ItemStack item) {
        if (isBanknote(item)) {
            ItemMeta meta = item.getItemMeta();
            if (meta != null && meta.hasDisplayName()) {
                Component dn = meta.displayName();
                if (dn != null) {
                    return LegacyComponentSerializer.legacySection().serialize(dn);
                }
            }
        }
        String key = item.getType().name();
        String custom = getConfig().getString("item-names." + key);
        if (custom != null && !custom.isBlank()) {
            return color(custom);
        }
        StringBuilder sb = new StringBuilder();
        for (String part : key.toLowerCase(Locale.ROOT).split("_")) {
            if (part.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    //  GUI wyboru koloru
    // ------------------------------------------------------------------

    private void openChoose(Player p, ItemStack hand) {
        ChooseHolder holder = new ChooseHolder(p.getUniqueId(), hand.clone());
        Inventory inv = Bukkit.createInventory(holder, 27, legacy("§6§lRuletka §8» §7wybierz kolor"));
        holder.inv = inv;

        ItemStack filler = item(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int i = 0; i < 27; i++) {
            inv.setItem(i, filler);
        }
        int total = totalWeight();
        for (Choice c : Choice.values()) {
            inv.setItem(c.slot, item(c.pane, display(c),
                    "§7Mnoznik wygranej: §ax" + multiplier(c),
                    "§7Szansa: §e" + weight(c) + "/" + total,
                    "",
                    "§eKliknij, aby obstawic!"));
        }
        inv.setItem(4, item(Material.OAK_SIGN, "§fTwoja stawka:", "§7(przedmiot nizej)"));
        inv.setItem(22, holder.snapshot.clone());
        p.openInventory(inv);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onClick(InventoryClickEvent e) {
        InventoryHolder h = e.getView().getTopInventory().getHolder();
        if (!(h instanceof ChooseHolder) && !(h instanceof SpinHolder)) {
            return;
        }
        e.setCancelled(true);
        if (!(h instanceof ChooseHolder choose)) {
            return;
        }
        if (!(e.getWhoClicked() instanceof Player p)) {
            return;
        }
        if (e.getClickedInventory() != e.getView().getTopInventory()) {
            return;
        }
        if (choose.chosen) {
            return;
        }
        Choice picked = null;
        for (Choice c : Choice.values()) {
            if (c.slot == e.getRawSlot()) {
                picked = c;
            }
        }
        if (picked == null) {
            return;
        }
        startSpin(p, choose, picked);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onDrag(InventoryDragEvent e) {
        InventoryHolder h = e.getView().getTopInventory().getHolder();
        if (h instanceof ChooseHolder || h instanceof SpinHolder) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        if (e.getInventory().getHolder() instanceof ChooseHolder choose && !choose.chosen) {
            busy.remove(choose.owner);
        }
    }

    // ------------------------------------------------------------------
    //  Start losowania
    // ------------------------------------------------------------------

    private void startSpin(Player p, ChooseHolder choose, Choice picked) {
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand.getType().isAir() || !isAllowed(hand) || !hand.isSimilar(choose.snapshot)) {
            msg(p, "item-changed");
            p.closeInventory(); // chosen == false -> onClose zwolni blokade
            return;
        }

        // 1) NATYCHMIAST zabieramy cala stawke z glownej reki.
        ItemStack bet = hand.clone();
        p.getInventory().setItemInMainHand(new ItemStack(Material.AIR));
        choose.chosen = true;

        // 2) Losujemy wynik z gory i budujemy tasme.
        Choice result = roll();
        int len = steps + 9;
        int centerIdx = steps + 4;
        Choice[] tape = new Choice[len];
        for (int i = 0; i < len; i++) {
            tape[i] = roll();
        }
        tape[centerIdx] = result;

        Spin spin = new Spin(p.getUniqueId(), p.getName(), bet, itemName(bet), picked, result, tape, steps);
        active.put(p.getUniqueId(), spin);

        // 3) Otwieramy GUI losowania w nastepnym ticku.
        Bukkit.getScheduler().runTask(this, () -> {
            if (spin.finished) {
                return;
            }
            Player pl = Bukkit.getPlayer(spin.uuid);
            if (pl == null) {
                finish(spin);
                return;
            }
            SpinHolder sh = new SpinHolder(spin);
            Inventory inv = Bukkit.createInventory(sh, 27, legacy("§6§lRuletka §8» §7losowanie..."));
            sh.inv = inv;
            spin.holder = sh;

            ItemStack filler = item(Material.GRAY_STAINED_GLASS_PANE, " ");
            for (int i = 0; i < 27; i++) {
                inv.setItem(i, filler);
            }
            inv.setItem(4, item(Material.HOPPER, "§e▼ §fWynik §e▼"));
            inv.setItem(22, item(Material.LEVER, "§e▲ §fWynik §e▲"));
            render(spin, 0);
            pl.openInventory(inv);
            runStep(spin, 0);
        });
    }

    private void runStep(Spin s, int i) {
        if (s.finished) {
            return;
        }
        Player p = Bukkit.getPlayer(s.uuid);
        if (p == null || !p.isOnline()) {
            finish(s);
            return;
        }
        render(s, i);
        float pitch = 1.0f + (0.6f * i / s.steps);
        p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_HAT, 0.8f, pitch);

        if (i >= s.steps) {
            s.task = Bukkit.getScheduler().runTaskLater(this, () -> finish(s), 14L);
            return;
        }
        long delay = 1L + (long) ((double) slowdown * i * i / ((double) s.steps * s.steps));
        final int next = i + 1;
        s.task = Bukkit.getScheduler().runTaskLater(this, () -> runStep(s, next), delay);
    }

    private void render(Spin s, int offset) {
        if (s.holder == null || s.holder.inv == null) {
            return;
        }
        for (int i = 0; i < 9; i++) {
            s.holder.inv.setItem(9 + i, panes.get(s.tape[offset + i]).clone());
        }
    }

    // ------------------------------------------------------------------
    //  Koniec losowania
    // ------------------------------------------------------------------

    private void finish(Spin s) {
        if (s.finished) {
            return;
        }
        s.finished = true;
        if (s.task != null) {
            s.task.cancel();
        }
        active.remove(s.uuid);
        busy.remove(s.uuid);

        Player p = Bukkit.getPlayer(s.uuid);
        boolean online = p != null && p.isOnline() && !s.offline;
        boolean win = s.picked == s.result;
        int betAmount = s.bet.getAmount();
        int winAmount = win ? betAmount * multiplier(s.picked) : 0;

        if (win) {
            List<ItemStack> stacks = split(s.bet, winAmount);
            if (online) {
                give(p, stacks);
            } else {
                addPending(s.uuid, stacks);
            }
        }

        if (online) {
            if (s.holder != null && s.holder.inv != null) {
                ItemStack rp = panes.get(s.result).clone();
                for (int i = 0; i < 9; i++) {
                    if (i != 4) {
                        s.holder.inv.setItem(i, rp);
                    }
                }
                for (int i = 18; i < 27; i++) {
                    if (i != 22) {
                        s.holder.inv.setItem(i, rp);
                    }
                }
            }
            if (win) {
                p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1f);
            } else {
                p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
            }
        }

        String template = getConfig().getString(
                win ? "broadcast-messages.win" : "broadcast-messages.lose",
                win ? "&6[Ruletka] &f{player} wygral {win_amount}x {item}"
                    : "&6[Ruletka] &f{player} przegral {amount}x {item}");
        String text = color(template)
                .replace("{player}", s.playerName)
                .replace("{amount}", String.valueOf(betAmount))
                .replace("{item}", s.itemName)
                .replace("{bet_color}", display(s.picked))
                .replace("{win_amount}", String.valueOf(winAmount))
                .replace("{result_color}", display(s.result));

        if (getConfig().getBoolean("broadcast", true)) {
            Bukkit.broadcastMessage(text);
        } else if (online) {
            p.sendMessage(text);
        }

        if (online && !shuttingDown && s.holder != null) {
            Bukkit.getScheduler().runTaskLater(this, () -> {
                Player pl = Bukkit.getPlayer(s.uuid);
                if (pl != null && pl.getOpenInventory().getTopInventory().getHolder() == s.holder) {
                    pl.closeInventory();
                }
            }, 50L);
        }
    }

    private List<ItemStack> split(ItemStack proto, int total) {
        List<ItemStack> out = new ArrayList<>();
        int max = Math.max(1, proto.getMaxStackSize());
        int remaining = total;
        while (remaining > 0) {
            int n = Math.min(max, remaining);
            ItemStack stack = proto.clone();
            stack.setAmount(n);
            out.add(stack);
            remaining -= n;
        }
        return out;
    }

    private void give(Player p, List<ItemStack> stacks) {
        boolean dropped = false;
        for (ItemStack stack : stacks) {
            Map<Integer, ItemStack> left = p.getInventory().addItem(stack);
            for (ItemStack rest : left.values()) {
                p.getWorld().dropItem(p.getLocation(), rest);
                dropped = true;
            }
        }
        if (dropped) {
            msg(p, "inventory-full");
        }
    }

    // ------------------------------------------------------------------
    //  Wygrane offline (pending.yml)
    // ------------------------------------------------------------------

    private void addPending(UUID uuid, List<ItemStack> items) {
        List<ItemStack> all = new ArrayList<>();
        List<?> old = pending.getList("pending." + uuid);
        if (old != null) {
            for (Object o : old) {
                if (o instanceof ItemStack is) {
                    all.add(is);
                }
            }
        }
        all.addAll(items);
        pending.set("pending." + uuid, all);
        savePending();
    }

    private void savePending() {
        try {
            pending.save(pendingFile);
        } catch (IOException ex) {
            getLogger().severe("Nie mozna zapisac pending.yml: " + ex.getMessage());
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        if (pending == null || !pending.contains("pending." + p.getUniqueId())) {
            return;
        }
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!p.isOnline()) {
                return;
            }
            List<?> list = pending.getList("pending." + p.getUniqueId());
            pending.set("pending." + p.getUniqueId(), null);
            savePending();
            if (list == null) {
                return;
            }
            List<ItemStack> items = new ArrayList<>();
            for (Object o : list) {
                if (o instanceof ItemStack is) {
                    items.add(is);
                }
            }
            if (!items.isEmpty()) {
                give(p, items);
                msg(p, "pending-delivered");
            }
        }, 40L);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Spin s = active.get(e.getPlayer().getUniqueId());
        if (s != null) {
            s.offline = true; // wygrana trafi do pending.yml
            finish(s);
        }
        busy.remove(e.getPlayer().getUniqueId());
    }

    // ------------------------------------------------------------------
    //  Losowanie koloru
    // ------------------------------------------------------------------

    private Choice roll() {
        int total = totalWeight();
        if (total <= 0) {
            return Choice.RED;
        }
        int r = ThreadLocalRandom.current().nextInt(total);
        for (Choice c : Choice.values()) {
            r -= weight(c);
            if (r < 0) {
                return c;
            }
        }
        return Choice.BLACK;
    }

    private int totalWeight() {
        int t = 0;
        for (Choice c : Choice.values()) {
            t += weight(c);
        }
        return t;
    }

    private int weight(Choice c) {
        return Math.max(0, getConfig().getInt("colors." + c.key + ".weight", c.defWeight));
    }

    private int multiplier(Choice c) {
        return Math.max(1, getConfig().getInt("colors." + c.key + ".multiplier", c.defMult));
    }

    private String display(Choice c) {
        return color(getConfig().getString("colors." + c.key + ".display", c.defName));
    }

    // ------------------------------------------------------------------
    //  /ruleta inspect
    // ------------------------------------------------------------------

    private void inspect(Player p) {
        ItemStack it = p.getInventory().getItemInMainHand();
        if (it.getType().isAir()) {
            p.sendMessage("§cTrzymaj przedmiot (np. banknot) w glownej rece!");
            return;
        }
        ItemMeta meta = it.getItemMeta();
        List<String> out = new ArrayList<>();
        out.add("§6=== Ruletka: inspekcja przedmiotu ===");
        out.add("§eMaterial: §f" + it.getType().name());
        out.add("§eIlosc: §f" + it.getAmount());
        out.add("§eRozpoznany jako banknot: §f" + isBanknote(it));
        out.add("§eDozwolona ruda/surowiec: §f" + allowed.contains(it.getType()));
        String components = "";
        if (meta != null) {
            if (meta.hasDisplayName() && meta.displayName() != null) {
                Component dn = meta.displayName();
                out.add("§eNazwa (tekst): §f" + plain(dn));
                out.add("§eNazwa (z kodami &): §f"
                        + LegacyComponentSerializer.legacySection().serialize(dn).replace('§', '&'));
            } else {
                out.add("§eNazwa: §7(brak)");
            }
            List<Component> lore = meta.lore();
            if (lore == null || lore.isEmpty()) {
                out.add("§eLore: §7(brak)");
            } else {
                int n = 1;
                for (Component line : lore) {
                    out.add("§eLore " + n + ": §f" + plain(line)
                            + " §7[" + LegacyComponentSerializer.legacySection().serialize(line).replace('§', '&') + "]");
                    n++;
                }
            }
            PersistentDataContainer pdc = meta.getPersistentDataContainer();
            if (pdc.getKeys().isEmpty()) {
                out.add("§ePDC: §7(brak kluczy)");
            } else {
                for (NamespacedKey k : pdc.getKeys()) {
                    out.add("§ePDC: §a" + k + " §7= §f" + pdcValue(pdc, k));
                }
            }
            components = componentString(meta);
            out.add("§ePelny zapis komponentow: §7(zobacz konsole serwera)");
        }
        for (String line : out) {
            p.sendMessage(line);
        }
        getLogger().info("---- Ruletka inspect (" + p.getName() + ") ----");
        for (String line : out) {
            getLogger().info(line.replaceAll("§.", ""));
        }
        getLogger().info("Komponenty: " + components);
    }

    private String pdcValue(PersistentDataContainer pdc, NamespacedKey k) {
        try {
            if (pdc.has(k, PersistentDataType.STRING)) {
                return "STRING: " + pdc.get(k, PersistentDataType.STRING);
            }
            if (pdc.has(k, PersistentDataType.INTEGER)) {
                return "INTEGER: " + pdc.get(k, PersistentDataType.INTEGER);
            }
            if (pdc.has(k, PersistentDataType.LONG)) {
                return "LONG: " + pdc.get(k, PersistentDataType.LONG);
            }
            if (pdc.has(k, PersistentDataType.DOUBLE)) {
                return "DOUBLE: " + pdc.get(k, PersistentDataType.DOUBLE);
            }
            if (pdc.has(k, PersistentDataType.FLOAT)) {
                return "FLOAT: " + pdc.get(k, PersistentDataType.FLOAT);
            }
            if (pdc.has(k, PersistentDataType.SHORT)) {
                return "SHORT: " + pdc.get(k, PersistentDataType.SHORT);
            }
            if (pdc.has(k, PersistentDataType.BYTE)) {
                return "BYTE: " + pdc.get(k, PersistentDataType.BYTE);
            }
            if (pdc.has(k, PersistentDataType.BOOLEAN)) {
                return "BOOLEAN: " + pdc.get(k, PersistentDataType.BOOLEAN);
            }
        } catch (Exception ignored) {
            // ignorujemy - pokaz nizej
        }
        return "(zlozony typ danych)";
    }

    /** Refleksja: metoda getAsComponentString moze nie istniec w kazdej wersji API. */
    private String componentString(ItemMeta meta) {
        try {
            Object o = ItemMeta.class.getMethod("getAsComponentString").invoke(meta);
            return String.valueOf(o);
        } catch (Throwable t) {
            return "(niedostepne w tej wersji API)";
        }
    }

    // ------------------------------------------------------------------
    //  Narzedzia
    // ------------------------------------------------------------------

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String color(String s) {
        return s == null ? "" : s.replace('&', '§');
    }

    private static String plain(Component c) {
        return c == null ? "" : PlainTextComponentSerializer.plainText().serialize(c);
    }

    private static Component legacy(String s) {
        return LegacyComponentSerializer.legacySection().deserialize(s)
                .decoration(TextDecoration.ITALIC, false);
    }

    private ItemStack item(Material material, String name, String... lore) {
        ItemStack it = new ItemStack(material);
        ItemMeta meta = it.getItemMeta();
        meta.displayName(legacy(name));
        if (lore.length > 0) {
            List<Component> lines = new ArrayList<>();
            for (String l : lore) {
                lines.add(legacy(l));
            }
            meta.lore(lines);
        }
        it.setItemMeta(meta);
        return it;
    }

    private void msg(CommandSender to, String key) {
        String prefix = color(getConfig().getString("messages.prefix", ""));
        to.sendMessage(prefix + color(getConfig().getString("messages." + key, key)));
    }
}
