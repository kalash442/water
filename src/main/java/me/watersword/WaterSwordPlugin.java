package me.watersword;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.*;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.*;
import org.bukkit.util.RayTraceResult;
import java.util.HashMap;
import java.util.Map;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Vector;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

public final class WaterSwordPlugin extends JavaPlugin implements Listener {
    private static final NamespacedKey MODEL = new NamespacedKey("watersword", "water_sword");

    private final Map<UUID, Runnable> trapped = new HashMap<>(); // кто в куполе -> как освободить
    private final Map<String, Long> cooldowns = new HashMap<>();

    @Override
    public void onDisable() {
        new java.util.ArrayList<>(trapped.values()).forEach(Runnable::run);
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getServer().getPluginManager().registerEvents(this, this);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) return true;
        ItemStack sword = new ItemStack(Material.DIAMOND_SWORD);
        ItemMeta meta = sword.getItemMeta();
        meta.setItemModel(MODEL);
        meta.displayName(Component.text("Water Sword"));
        sword.setItemMeta(meta);
        player.getInventory().addItem(sword);
        return true;
    }

    private boolean isWaterSword(ItemStack item) {
        if (item == null || !item.getType().name().endsWith("_SWORD") || !item.hasItemMeta()) return false;
        ItemMeta meta = item.getItemMeta();
        if (meta.hasItemModel() && MODEL.equals(meta.getItemModel())) return true;
        if (!meta.hasDisplayName()) return false;
        String name = PlainTextComponentSerializer.plainText().serialize(meta.displayName());
        return name.equals("Water Sword") || name.equals("Водяной меч");
    }

    @EventHandler
    public void onUse(PlayerInteractEvent event) {
        Action action = event.getAction();
        if (event.getHand() != EquipmentSlot.HAND || trapped.containsKey(event.getPlayer().getUniqueId())) return;
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) return;
        Player player = event.getPlayer();
        if (action == Action.RIGHT_CLICK_BLOCK && !player.isSneaking()
                && event.getClickedBlock().getType().isInteractable()) return;
        use(player, event.getItem());
    }

    @EventHandler
    public void onUseOnEntity(PlayerInteractEntityEvent event) {
        if (event.getHand() != EquipmentSlot.HAND || event.isCancelled()) return;
        use(event.getPlayer(), event.getPlayer().getInventory().getItemInMainHand());
    }

    private void use(Player player, ItemStack item) {
        if (!isWaterSword(item) || !player.hasPermission("watersword.use")) return;
        if (player.isSneaking()) {
            LivingEntity target = findTarget(player);
            if (target == null) {
                player.sendActionBar(Component.text("Наведись на противника"));
            } else if (ready(player, "bubble", getConfig().getInt("bubble-cooldown-seconds"))) {
                trap(target);
            }
        } else if (ready(player, "wave", getConfig().getInt("cooldown-seconds"))) {
            launchWave(player);
        }
    }

    private boolean ready(Player player, String ability, int seconds) {
        String key = player.getUniqueId() + ability;
        long now = System.currentTimeMillis();
        long left = cooldowns.getOrDefault(key, 0L) - now;
        if (left > 0) {
            player.sendActionBar(Component.text("Перезарядка: " + (left / 1000 + 1) + " с"));
            return false;
        }
        cooldowns.put(key, now + seconds * 1000L);
        return true;
    }

    private LivingEntity findTarget(Player player) {
        World world = player.getWorld();
        Location eye = player.getEyeLocation();
        Vector dir = eye.getDirection();
        double range = getConfig().getDouble("bubble-range");
        RayTraceResult result = world.rayTraceEntities(eye, dir, range, 0.3, e ->
                e instanceof LivingEntity && !(e instanceof ArmorStand) && !e.equals(player)
                        && !trapped.containsKey(e.getUniqueId()));
        if (result == null || !(result.getHitEntity() instanceof LivingEntity target)) return null;
        double dist = result.getHitPosition().distance(eye.toVector());
        if (world.rayTraceBlocks(eye, dir, dist, FluidCollisionMode.NEVER, true) != null) return null;
        if (target instanceof Player other && (!world.getPVP() || other.getGameMode() == GameMode.CREATIVE
                || other.getGameMode() == GameMode.SPECTATOR)) return null;
        return target;
    }

    private void trap(LivingEntity target) {
        UUID id = target.getUniqueId();
        World world = target.getWorld();
        target.leaveVehicle();
        target.eject();
        target.setGliding(false);
        boolean gravity = target.hasGravity();
        boolean ai = target.hasAI();
        target.setGravity(false);
        if (!(target instanceof Player)) target.setAI(false);
        if (target instanceof Player p) p.closeInventory();

        Location start = target.getLocation();
        int height = getConfig().getInt("bubble-height");
        int duration = getConfig().getInt("bubble-seconds") * 20;
        Particle.DustOptions blue = new Particle.DustOptions(Color.fromRGB(60, 170, 255), 1.1f);
        world.playSound(start, Sound.BLOCK_BUBBLE_COLUMN_UPWARDS_AMBIENT, 2f, 1f);

        BukkitRunnable task = new BukkitRunnable() {
            int tick = 0;
            double lift = 0;

            @Override
            public void run() {
                if (tick++ >= duration || !target.isValid() || target.isDead() || target.getWorld() != world) {
                    Runnable release = trapped.get(id);
                    if (release != null) release.run();
                    return;
                }
                // поднимаем за первую секунду; у потолка останавливаемся
                double next = Math.min(height, tick * height / 20.0);
                Location head = start.clone().add(0, next + target.getHeight(), 0);
                if (head.getBlock().isPassable()) lift = next;
                Location to = start.clone().add(0, lift, 0);
                to.setYaw(target.getLocation().getYaw());
                to.setPitch(target.getLocation().getPitch());
                target.teleport(to);
                target.setVelocity(new Vector());
                target.setFallDistance(0);

                if (tick % 3 != 0) return;
                Location center = to.clone().add(0, target.getHeight() / 2, 0);
                double radius = Math.max(1.3, target.getHeight() * 0.7);
                for (int i = 0; i < 70; i++) {
                    double y = 1 - 2 * (i + 0.5) / 70;
                    double r = Math.sqrt(1 - y * y);
                    double angle = i * 2.39996 + tick * 0.05;
                    Location point = center.clone().add(
                            Math.cos(angle) * r * radius, y * radius, Math.sin(angle) * r * radius);
                    world.spawnParticle(Particle.DUST, point, 1, 0, 0, 0, 0, blue);
                    if (i % 7 == 0) world.spawnParticle(Particle.BUBBLE_POP, point, 1, 0, 0, 0, 0);
                }
            }
        };
        trapped.put(id, () -> {
            trapped.remove(id);
            task.cancel();
            target.setGravity(gravity);
            if (!(target instanceof Player)) target.setAI(ai);
            target.setFallDistance(0);
            world.playSound(target.getLocation(), Sound.ENTITY_PLAYER_SPLASH, 1f, 1f);
        });
        task.runTaskTimer(this, 0L, 1L);
    }

    // пока игрок в куполе, ему запрещено всё
    private void block(Entity entity, Cancellable event) {
        if (entity != null && trapped.containsKey(entity.getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void a(PlayerInteractEvent e) { block(e.getPlayer(), e); }
    @EventHandler(priority = EventPriority.LOWEST)
    public void b(PlayerInteractEntityEvent e) { block(e.getPlayer(), e); }
    @EventHandler
    public void c(EntityDamageByEntityEvent e) { block(e.getDamager(), e); }
    @EventHandler
    public void d(BlockBreakEvent e) { block(e.getPlayer(), e); }
    @EventHandler
    public void e(BlockPlaceEvent e) { block(e.getPlayer(), e); }
    @EventHandler
    public void f(PlayerItemConsumeEvent e) { block(e.getPlayer(), e); }
    @EventHandler
    public void g(PlayerDropItemEvent e) { block(e.getPlayer(), e); }
    @EventHandler
    public void h(PlayerSwapHandItemsEvent e) { block(e.getPlayer(), e); }
    @EventHandler
    public void i(PlayerItemHeldEvent e) { block(e.getPlayer(), e); }
    @EventHandler
    public void j(InventoryClickEvent e) { block(e.getWhoClicked(), e); }
    @EventHandler
    public void k(PlayerCommandPreprocessEvent e) { block(e.getPlayer(), e); }
    @EventHandler
    public void l(ProjectileLaunchEvent e) {
        if (e.getEntity().getShooter() instanceof Entity shooter) block(shooter, e);
    }
    @EventHandler
    public void m(PlayerTeleportEvent e) {
        if (e.getCause() == PlayerTeleportEvent.TeleportCause.ENDER_PEARL) block(e.getPlayer(), e);
    }
    @EventHandler
    public void quit(PlayerQuitEvent e) {
        Runnable release = trapped.get(e.getPlayer().getUniqueId());
        if (release != null) release.run();
    }

    private void launchWave(Player player) {
        World world = player.getWorld();
        Location start = player.getLocation();
        double yaw = Math.toRadians(start.getYaw());
        Vector forward = new Vector(-Math.sin(yaw), 0, Math.cos(yaw));
        Vector side = new Vector(-forward.getZ(), 0, forward.getX());
        int distance = getConfig().getInt("distance");
        double half = getConfig().getDouble("width") / 2.0;
        Set<UUID> hit = new HashSet<>();
        Particle.DustOptions blue = new Particle.DustOptions(Color.fromRGB(40, 140, 255), 1.6f);
        world.playSound(start, Sound.ITEM_TRIDENT_RIPTIDE_1, 1f, 1f);

        new BukkitRunnable() {
            int step = 1;

            @Override
            public void run() {
                if (step > distance || !player.isOnline() || player.getWorld() != world) {
                    cancel();
                    return;
                }
                Location center = start.clone().add(forward.clone().multiply(step));
                for (double s = -half; s <= half; s += 0.5) {
                    Location p = center.clone().add(side.clone().multiply(s));
                    double crest = 0.6 + 0.4 * Math.cos(s / half * Math.PI / 2);
                    world.spawnParticle(Particle.DUST, p.clone().add(0, crest, 0), 2, 0.15, 0.25, 0.15, 0, blue);
                    world.spawnParticle(Particle.SPLASH, p.clone().add(0, 0.3, 0), 6, 0.2, 0.2, 0.2, 0);
                    world.spawnParticle(Particle.BUBBLE_POP, p.clone().add(0, crest + 0.3, 0), 1, 0.1, 0.1, 0.1, 0);
                }
                world.playSound(center, Sound.ENTITY_PLAYER_SPLASH, 0.5f, 1.2f);

                for (Entity entity : world.getNearbyEntities(center, half + 1, 3, half + 1)) {
                    if (!(entity instanceof LivingEntity target) || entity instanceof ArmorStand) continue;
                    if (entity.equals(player) || hit.contains(entity.getUniqueId())) continue;
                    Vector rel = entity.getLocation().toVector().subtract(start.toVector());
                    double ahead = rel.dot(forward);
                    if (ahead < step - 1 || ahead > step + 0.5) continue;
                    if (Math.abs(rel.dot(side)) > half || rel.getY() < -1.5 || rel.getY() > 2.5) continue;
                    hit.add(entity.getUniqueId());
                    double before = target.getHealth() + target.getAbsorptionAmount();
                    target.damage(getConfig().getDouble("damage"), player);
                    // урон отменён (приват, выключенный PvP, креатив): не толкаем и не замедляем
                    if (target.getHealth() + target.getAbsorptionAmount() >= before) continue;
                    target.setVelocity(forward.clone().multiply(getConfig().getDouble("knockback")).setY(0.5));
                    target.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS,
                            getConfig().getInt("slow-seconds") * 20,
                            Math.max(0, getConfig().getInt("slow-level") - 1)));
                }
                step++;
            }
        }.runTaskTimer(this, 0L, 2L);
    }
}
