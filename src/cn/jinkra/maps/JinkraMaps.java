package cn.jinkra.maps;

import io.github.steaf23.bingoreloaded.BingoReloaded;
import io.github.steaf23.bingoreloaded.data.world.WorldData;
import io.github.steaf23.bingoreloaded.data.world.WorldGroup;
import io.github.steaf23.bingoreloaded.gameloop.GameManager;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;
import org.bukkit.Bukkit;
import org.bukkit.GameRule;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

/** Bingo 地图池：没人时提前生成地图，每局换图时直接拿一张用。池子空了就按 Bingo 原来的办法现场生成。 */
public final class JinkraMaps extends JavaPlugin implements Listener {
    private static final String[] PARTS = {"", "_nether", "_the_end"};
    private static final String TEMP = "jinkra_pool"; // 正在生成的那张图的世界名
    private static final String FRESH = "jinkra-maps.txt"; // 世界文件夹里有它，表示这张图来自地图池、还没人玩过

    private Path worlds, pool;
    private GameManager games;
    private WorldData original;
    private int spread, size, radius, netherRadius, parallel, idleSeconds;
    private List<String> others;
    private String lobby; // 等待区的世界名

    private WorldGroup building; // 正在生成的地图
    private int next, inFlight, idle;
    private long startedAt;
    private int startedFrom;
    private volatile int elsewhere; // 其他子服一共有多少人
    private boolean moving;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        size = getConfig().getInt("maps");
        radius = getConfig().getInt("radius") >> 4;
        netherRadius = getConfig().getInt("nether-radius") >> 4;
        parallel = getConfig().getInt("parallel-chunks");
        idleSeconds = getConfig().getInt("idle-seconds");
        others = getConfig().getStringList("other-servers");

        BingoReloaded bingo = (BingoReloaded) Bukkit.getPluginManager().getPlugin("BingoReloaded");
        worlds = bingo.getDataFolder().toPath().resolve("worlds");
        pool = getDataFolder().toPath().resolve("pool");
        games = bingo.getGameManager();
        var bc = YamlConfiguration.loadConfiguration(new File(bingo.getDataFolder(), "config.yml"));
        spread = bc.getInt("teleportMaxDistance");
        lobby = bc.getString("slattLobbyWorld", "world");
        if (spread > radius << 4) getLogger().warning("teleportMaxDistance 是 " + spread + "，超过了提前生成的范围 " + (radius << 4) + "，玩家会落到没生成过的地方");
        try {
            Files.createDirectories(pool);
            var f = GameManager.class.getDeclaredField("worldData");
            f.setAccessible(true);
            original = (WorldData) f.get(games);
            f.set(games, new WorldData(bingo) {
                @Override
                public WorldGroup createWorldGroup(String name) {
                    take(name);
                    WorldGroup g = super.createWorldGroup(name);
                    for (int i = 0; i < 20 && tooWet(g.getOverworld()) && destroyWorldGroup(g); i++) g = super.createWorldGroup(name);
                    return g;
                }
            });
        } catch (Exception e) {
            getLogger().severe("接管换图失败，Bingo 会照旧现场生成地图：" + e);
            return;
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, this::everySecond, 100, 20);
        Bukkit.getScheduler().runTaskTimer(this, this::generate, 100, 1);
        Bukkit.getScheduler().runTaskTimerAsynchronously(this, () -> elsewhere = others.stream().mapToInt(JinkraMaps::online).sum(), 20, 60);
        getLogger().info("地图池里有 " + ready().size() + " 张，目标 " + size + " 张");
    }

    @Override
    public void onDisable() {
        if (building != null) saveProgress();
    }

    // ---------- 拿图 ----------

    /** Bingo 删掉旧图、要建新图的那一刻：把池子里的一张搬过去，它就会直接加载。 */
    private void take(String name) {
        if (Files.exists(worlds.resolve(name))) return; // 开服时已有的图照常加载
        for (Path map : ready()) {
            try {
                for (int i = PARTS.length - 1; i >= 0; i--) {
                    Path from = map.resolve("world" + PARTS[i]), to = worlds.resolve(name + PARTS[i]);
                    if (Files.exists(from)) { delete(to); Files.move(from, to, StandardCopyOption.ATOMIC_MOVE); }
                }
                Files.writeString(worlds.resolve(name).resolve(FRESH), map.getFileName().toString());
                delete(map);
                getLogger().info("换上地图 " + map.getFileName() + "，池里还剩 " + ready().size() + " 张");
                return;
            } catch (IOException e) {
                getLogger().warning("地图 " + map.getFileName() + " 搬不过去，换下一张：" + e);
                for (String p : PARTS) try { delete(worlds.resolve(name + p)); } catch (IOException ignored) { }
                try { Files.move(map, pool.resolve("坏-" + map.getFileName())); } catch (IOException ignored) { }
            }
        }
        getLogger().warning("地图池空了，这一局现场生成地图");
    }

    /** 池里能用的地图，旧的在前。 */
    private List<Path> ready() {
        try (Stream<Path> s = Files.list(pool)) {
            return s.filter(p -> p.getFileName().toString().startsWith("map-") && Files.exists(p.resolve("world").resolve("level.dat"))).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    @EventHandler
    public void onChange(PlayerChangedWorldEvent e) { played(e.getPlayer()); protect(e.getPlayer()); }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) { played(e.getPlayer()); protect(e.getPlayer()); }

    /** 有人进了比赛地图，这张图就算用过了。 */
    private void played(Player p) {
        File f = new File(p.getWorld().getWorldFolder(), FRESH);
        if (f.exists()) f.delete();
    }

    // ---------- 等待区保护 ----------

    /** 在等待区一直有生命恢复和饱和（回饱食度，免得饿死），离开就收回。只收无限时长的，不碰比赛里吃东西得到的。 */
    private void protect(Player p) {
        boolean in = p.getWorld().getName().equals(lobby);
        keep(p, PotionEffectType.REGENERATION, 1, in);
        keep(p, PotionEffectType.SATURATION, 0, in);
    }

    private static void keep(Player p, PotionEffectType type, int level, boolean in) {
        PotionEffect now = p.getPotionEffect(type);
        boolean ours = now != null && now.isInfinite();
        if (in && !ours) p.addPotionEffect(new PotionEffect(type, PotionEffect.INFINITE_DURATION, level, true, false, true));
        else if (!in && ours) p.removePotionEffect(type);
    }

    /** 出生点很高，一次摔死的话生命恢复救不了，所以等待区不算摔落伤害。 */
    @EventHandler(ignoreCancelled = true)
    public void onFall(EntityDamageEvent e) {
        if (e.getCause() == EntityDamageEvent.DamageCause.FALL && e.getEntity() instanceof Player p && p.getWorld().getName().equals(lobby)) e.setCancelled(true);
    }

    // ---------- 闲时生成 ----------

    private void everySecond() {
        Bukkit.getOnlinePlayers().forEach(this::protect); // 复活、喝牛奶后补上
        idle = Bukkit.getOnlinePlayers().isEmpty() && elsewhere == 0 ? idle + 1 : 0;
        if (idle < idleSeconds || moving) return;
        // 当前比赛地图不是新图（旧版留下的，或上次没打完就关服），趁没人换掉
        for (String name : new ArrayList<>(games.getSessionNames())) {
            Path w = worlds.resolve(name);
            if (Files.exists(w) && !Files.exists(w.resolve(FRESH)) && !games.isSessionRunning(name)
                && (!ready().isEmpty() || tooWet(Bukkit.getWorld(w.toString().replace('\\', '/'))))) {
                games.resetSessionWorld(name);
                return;
            }
        }
        if (building == null && ready().size() < size) begin();
        else if (building != null && next >= total() && inFlight == 0) finish();
    }

    /**
     * 传送范围内陆地太少。Bingo 选落点时抽到海洋或河流就一直重抽，全是水会把服务器卡死，这种图不能用。
     * 它第一次在整个范围里抽，重抽时只在 x、z 都为正的那四分之一里抽，所以两处都要有一半以上是陆地。
     */
    private boolean tooWet(World w) {
        if (w == null) return false;
        var biomes = w.vanillaBiomeProvider();
        int land = 0, corner = 0;
        for (int i = 0; i < 400; i++) {
            int x = spread * (i % 20 * 2 - 19) / 20, z = spread * (i / 20 * 2 - 19) / 20;
            String b = biomes.getBiome(w, x, 64, z).getKey().getKey();
            if (b.contains("ocean") || b.equals("river")) continue;
            land++;
            if (x > 0 && z > 0) corner++;
        }
        return land < 200 || corner < 50;
    }

    private void begin() {
        building = original.createWorldGroup(TEMP);
        if (tooWet(building.getOverworld())) { // 海太多，扔掉，下一秒换个种子再来
            original.destroyWorldGroup(building);
            building = null;
            return;
        }
        next = 0;
        try { // 改过范围的话，旧进度对不上，从头过一遍；已经有的区块只是读出来，很快
            String[] p = Files.readString(progress()).trim().split(" ");
            if (p.length == 3 && p[1].equals(String.valueOf(radius)) && p[2].equals(String.valueOf(netherRadius))) next = Integer.parseInt(p[0]);
        } catch (Exception ignored) { }
        for (World w : List.of(building.getOverworld(), building.getNetherWorld(), building.getEndWorld())) w.setGameRule(GameRule.SPAWN_CHUNK_RADIUS, 0);
        startedAt = System.currentTimeMillis();
        startedFrom = next;
        getLogger().info((next > 0 ? "接着生成上次没做完的地图，已有 " + next + "/" : "开始生成新地图，共 ") + total() + " 个区块");
    }

    private int side(int r) { return r * 2 + 1; }

    private int total() { return side(radius) * side(radius) + side(netherRadius) * side(netherRadius); }

    private void generate() {
        if (building == null || moving || elsewhere > 0 || !Bukkit.getOnlinePlayers().isEmpty() || idle < idleSeconds) return;
        int over = side(radius) * side(radius);
        while (inFlight < parallel && next < total()) {
            boolean n = next >= over;
            int i = n ? next - over : next, r = n ? netherRadius : radius;
            next++;
            inFlight++;
            (n ? building.getNetherWorld() : building.getOverworld()).getChunkAtAsync(i % side(r) - r, i / side(r) - r, true)
                .whenComplete((c, e) -> { if (e != null) getLogger().warning("有个区块没生成出来：" + e); inFlight--; });
        }
    }

    private void finish() {
        WorldGroup g = building;
        long seconds = (System.currentTimeMillis() - startedAt) / 1000;
        for (World w : List.of(g.getOverworld(), g.getNetherWorld(), g.getEndWorld())) {
            if (Bukkit.getWorld(w.getUID()) != null && !Bukkit.unloadWorld(w, true)) { getLogger().warning(w.getName() + " 暂时卸载不了，稍后再试"); return; }
        }
        building = null;
        moving = true;
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            String name = "map-" + System.currentTimeMillis();
            Path tmp = pool.resolve("tmp-" + name);
            try {
                Files.createDirectories(tmp);
                Files.deleteIfExists(progress());
                for (String p : PARTS) move(worlds.resolve(TEMP + p), tmp.resolve("world" + p));
                Files.move(tmp, pool.resolve(name));
                getLogger().info("地图 " + name + " 做好了，用时 " + seconds + " 秒、" + (total() - startedFrom) + " 个区块；池里有 " + ready().size() + "/" + size + " 张");
            } catch (IOException e) {
                getLogger().warning("地图做好了但放不进池子：" + e);
            }
            moving = false;
        });
    }

    /** Windows 上世界刚卸载时文件可能还占着，多试几次。 */
    private static void move(Path from, Path to) throws IOException {
        for (int i = 0; ; i++) {
            try { Files.move(from, to, StandardCopyOption.ATOMIC_MOVE); return; }
            catch (IOException e) {
                if (i >= 20) throw e;
                try { Thread.sleep(500); } catch (InterruptedException x) { throw e; }
            }
        }
    }

    private Path progress() { return worlds.resolve(TEMP).resolve("jinkra-progress.txt"); }

    private void saveProgress() {
        try { Files.writeString(progress(), Math.max(0, next - parallel) + " " + radius + " " + netherRadius); } catch (IOException e) { getLogger().warning("进度没存下来：" + e); }
    }

    private static void delete(Path p) throws IOException {
        if (!Files.exists(p)) return;
        List<Path> all;
        try (Stream<Path> s = Files.walk(p)) { all = new ArrayList<>(s.toList()); }
        Collections.reverse(all);
        for (Path f : all) Files.delete(f);
    }

    /** 某个子服的在线人数：用服务器列表的老式查询，没开机或查不到当作没人。 */
    private static int online(String server) {
        String[] a = server.split(":");
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(a[0], Integer.parseInt(a[1])), 2000);
            s.setSoTimeout(2000);
            s.getOutputStream().write(new byte[]{(byte) 0xFE, 1});
            byte[] b = s.getInputStream().readAllBytes(); // 前 3 个字节是包号和长度
            String[] r = new String(b, 3, b.length - 3, StandardCharsets.UTF_16BE).split("\0");
            return Integer.parseInt(r[r.length - 2].trim());
        } catch (Exception e) {
            return 0;
        }
    }

    @Override
    public boolean onCommand(CommandSender to, Command c, String label, String[] args) {
        to.sendMessage("地图池：" + ready().size() + "/" + size + " 张可用；全服在线 " + (elsewhere + Bukkit.getOnlinePlayers().size()) + " 人");
        if (building == null) to.sendMessage(ready().size() >= size ? "已经备满，不用生成" : "等全服没人 " + idleSeconds + " 秒后开始生成");
        else {
            double s = (System.currentTimeMillis() - startedAt) / 1000.0;
            to.sendMessage("正在生成：" + next * 100L / total() + "%（" + next + "/" + total() + "），平均每秒 " + Math.round((next - startedFrom) / Math.max(1, s)) + " 个"
                + (idle < idleSeconds ? "，有人在线或刚走，暂停中" : ""));
        }
        return true;
    }
}
