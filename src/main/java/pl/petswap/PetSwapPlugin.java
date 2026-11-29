package pl.petswap;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public final class PetSwapPlugin extends JavaPlugin {

    private final AtomicBoolean busy = new AtomicBoolean(false);

    private Path caseFile;
    private String reloadCommand;
    private ZoneId zone;
    private List<LocalTime> times;
    private int slot;
    private List<Integer> pages;
    private boolean disableNeedUpdate;
    private boolean backup;
    private String broadcast;

    private File dataFile;
    private long lastApplied; // epoch millis zaplanowanej godziny, dla ktorej zamiana juz sie odbyla

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "data.yml");
        if (!loadSettings()) {
            getLogger().severe("Bledna konfiguracja - plugin nie bedzie zamienial petow. Popraw config.yml i uzyj /petswap reload.");
        }
        loadData();
        // Sprawdzanie co 30 s (start po 10 s).
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 20L * 10, 20L * 30);
    }

    private boolean loadSettings() {
        reloadConfig();
        FileConfiguration c = getConfig();
        try {
            caseFile = new File(c.getString("file", "")).toPath();
            reloadCommand = c.getString("reload-command", "getcase reload");
            zone = ZoneId.of(c.getString("timezone", "Europe/Warsaw"));
            List<LocalTime> t = new ArrayList<>();
            for (String s : c.getStringList("times")) {
                t.add(LocalTime.parse(s.trim()));
            }
            if (t.isEmpty()) {
                throw new IllegalArgumentException("Pusta lista 'times'.");
            }
            Collections.sort(t);
            times = t;
            slot = c.getInt("slot", 0);
            pages = new ArrayList<>(c.getIntegerList("pages"));
            if (pages.size() < 2) {
                throw new IllegalArgumentException("'pages' musi zawierac co najmniej 2 numery stron.");
            }
            if (new java.util.HashSet<>(pages).size() != pages.size()) {
                throw new IllegalArgumentException("Numery stron w 'pages' musza byc rozne.");
            }
            disableNeedUpdate = c.getBoolean("disable-need-update", true);
            backup = c.getBoolean("backup", true);
            broadcast = c.getString("broadcast", "");
            return true;
        } catch (Exception e) {
            getLogger().severe("Blad konfiguracji: " + e.getMessage());
            times = null;
            return false;
        }
    }

    private void loadData() {
        YamlConfiguration d = YamlConfiguration.loadConfiguration(dataFile);
        lastApplied = d.getLong("last-applied", 0L);
        if (lastApplied == 0L && times != null) {
            // Pierwsze uruchomienie: nie zamieniaj "z automatu", tylko zapamietaj ostatnia godzine.
            lastApplied = mostRecentDue(ZonedDateTime.now(zone)).toInstant().toEpochMilli();
            saveData();
        }
    }

    private void saveData() {
        YamlConfiguration d = new YamlConfiguration();
        d.set("last-applied", lastApplied);
        try {
            d.save(dataFile);
        } catch (IOException e) {
            getLogger().warning("Nie udalo sie zapisac data.yml: " + e.getMessage());
        }
    }

    private ZonedDateTime mostRecentDue(ZonedDateTime now) {
        ZonedDateTime best = null;
        LocalDate today = now.toLocalDate();
        for (int d = 0; d <= 1; d++) {
            for (LocalTime t : times) {
                ZonedDateTime cand = ZonedDateTime.of(today.minusDays(d), t, zone);
                if (!cand.isAfter(now) && (best == null || cand.isAfter(best))) {
                    best = cand;
                }
            }
        }
        return best;
    }

    private ZonedDateTime nextDue(ZonedDateTime now) {
        ZonedDateTime best = null;
        LocalDate today = now.toLocalDate();
        for (int d = 0; d <= 1; d++) {
            for (LocalTime t : times) {
                ZonedDateTime cand = ZonedDateTime.of(today.plusDays(d), t, zone);
                if (cand.isAfter(now) && (best == null || cand.isBefore(best))) {
                    best = cand;
                }
            }
        }
        return best;
    }

    private void tick() {
        if (times == null || busy.get()) {
            return;
        }
        ZonedDateTime due = mostRecentDue(ZonedDateTime.now(zone));
        long dueMillis = due.toInstant().toEpochMilli();
        if (dueMillis > lastApplied) {
            runSwap(dueMillis, null);
        }
    }

    /**
     * Zamiana asynchronicznie (plik), potem przeladowanie skrzyni na glownym watku.
     * dueMillis = godzina do zapamietania; -1 = zamiana reczna (nie zmienia harmonogramu).
     */
    private void runSwap(long dueMillis, CommandSender notify) {
        if (!busy.compareAndSet(false, true)) {
            if (notify != null) {
                notify.sendMessage(ChatColor.RED + "Zamiana juz trwa, sprobuj za chwile.");
            }
            return;
        }
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            String error = null;
            try {
                doSwapFile();
            } catch (Exception e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
                getLogger().severe("Zamiana nieudana: " + error);
            }
            final String err = error;
            Bukkit.getScheduler().runTask(this, () -> {
                try {
                    if (err == null) {
                        if (dueMillis > 0) {
                            lastApplied = dueMillis;
                            saveData();
                        }
                        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), reloadCommand);
                        if (broadcast != null && !broadcast.isEmpty()) {
                            Bukkit.broadcastMessage(ChatColor.translateAlternateColorCodes('&', broadcast));
                        }
                        getLogger().info("Zamieniono pety (slot " + slot + ", strony " + pages + ") i przeladowano skrzynie.");
                        if (notify != null) {
                            notify.sendMessage(ChatColor.GREEN + "Zamieniono pety i przeladowano skrzynie.");
                        }
                    } else if (notify != null) {
                        notify.sendMessage(ChatColor.RED + "Blad: " + err);
                    }
                } finally {
                    busy.set(false);
                }
            });
        });
    }

    private void doSwapFile() throws IOException {
        if (!Files.isRegularFile(caseFile)) {
            throw new IOException("Nie ma pliku: " + caseFile.toAbsolutePath() + " (ustaw 'file' w config.yml)");
        }
        String content = new String(Files.readAllBytes(caseFile), StandardCharsets.UTF_8);
        boolean crlf = content.contains("\r\n");
        List<String> lines = new ArrayList<>(Arrays.asList(content.replace("\r\n", "\n").split("\n", -1)));
        // split z -1 daje pusty ostatni element, gdy plik konczy sie nowa linia - usun, dopiszemy przy zapisie
        boolean endsWithNewline = !lines.isEmpty() && lines.get(lines.size() - 1).isEmpty();
        if (endsWithNewline) {
            lines.remove(lines.size() - 1);
        }

        List<String> swapped = SwapLogic.rotate(lines, slot, pages, disableNeedUpdate);

        String nl = crlf ? "\r\n" : "\n";
        String out = String.join(nl, swapped) + (endsWithNewline ? nl : "");

        if (backup) {
            Files.copy(caseFile, caseFile.resolveSibling(caseFile.getFileName() + ".bak"), StandardCopyOption.REPLACE_EXISTING);
        }
        Path tmp = caseFile.resolveSibling(caseFile.getFileName() + ".tmp");
        Files.write(tmp, out.getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(tmp, caseFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, caseFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("petswap.admin")) {
            sender.sendMessage(ChatColor.RED + "Brak uprawnien.");
            return true;
        }
        String sub = args.length == 0 ? "status" : args[0].toLowerCase();
        switch (sub) {
            case "now":
                if (times == null) {
                    sender.sendMessage(ChatColor.RED + "Bledna konfiguracja - sprawdz config.yml i konsole.");
                    return true;
                }
                // Reczna zamiana nie zmienia harmonogramu.
                runSwap(-1, sender);
                return true;
            case "reload":
                boolean ok = loadSettings();
                sender.sendMessage(ok ? ChatColor.GREEN + "Przeladowano config." : ChatColor.RED + "Blad w config.yml - szczegoly w konsoli.");
                return true;
            case "status":
                if (times == null) {
                    sender.sendMessage(ChatColor.RED + "Bledna konfiguracja - sprawdz config.yml i konsole.");
                    return true;
                }
                ZonedDateTime next = nextDue(ZonedDateTime.now(zone));
                DateTimeFormatter f = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");
                sender.sendMessage(ChatColor.GOLD + "Nastepna zamiana: " + ChatColor.WHITE + next.format(f) + " (" + zone + ")");
                sender.sendMessage(ChatColor.GOLD + "Ostatnia zamiana wg harmonogramu: " + ChatColor.WHITE
                        + Instant.ofEpochMilli(lastApplied).atZone(zone).format(f));
                sender.sendMessage(ChatColor.GOLD + "Plik: " + ChatColor.WHITE + caseFile + ChatColor.GRAY
                        + " | slot " + slot + ", strony " + pages);
                return true;
            default:
                sender.sendMessage(ChatColor.YELLOW + "/petswap <now|status|reload>");
                return true;
        }
    }
}
