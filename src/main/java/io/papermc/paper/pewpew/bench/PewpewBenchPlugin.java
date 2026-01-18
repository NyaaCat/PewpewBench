package io.papermc.paper.pewpew.bench;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.GameMode;
import org.bukkit.GameRule;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.Bed;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;

public final class PewpewBenchPlugin extends JavaPlugin implements Listener {
    private static final Material[] JOB_SITE_MATERIALS = new Material[] {
        Material.COMPOSTER,
        Material.LECTERN,
        Material.BLAST_FURNACE,
        Material.SMOKER,
        Material.CARTOGRAPHY_TABLE,
        Material.FLETCHING_TABLE,
        Material.GRINDSTONE,
        Material.LOOM,
        Material.SMITHING_TABLE,
        Material.STONECUTTER
    };

    private BenchConfig config;
    private World world;
    private final List<BenchCell> cells = new ArrayList<>();
    private final Map<UUID, BenchCell> cellByPlayer = new HashMap<>();
    private final List<Sample> samples = new ArrayList<>();
    private final AtomicBoolean started = new AtomicBoolean();
    private final List<PlayerSlot> slots = new ArrayList<>();
    private final Map<UUID, PlayerSlot> slotByPlayer = new HashMap<>();
    private final Deque<ChunkRequest> chunkQueue = new ArrayDeque<>();
    private final Map<UUID, Set<Long>> queuedChunks = new HashMap<>();
    private final List<PendingSlot> pendingSlots = new ArrayList<>();
    private BukkitTask multiworldInitTask;
    private BukkitTask chunkGenTask;
    private boolean multiworldReady;
    private boolean villagesPlaced;
    private boolean villageSetupStarted;
    private boolean cellsReady;
    private int nextSlotIndex;
    private int nextVillageIndex;
    private int villagerBootstrapIndex;
    private int chunkGenTotal;
    private int chunkGenProcessed;
    private String chunkGenLabel;
    private boolean dayPhase = true;
    private boolean summaryWritten;
    private boolean benchCompleted;
    private long benchStartTick;
    private long lastStatsMillis;
    private long tickCounter;
    private long phaseStartTick;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.config = BenchConfig.from(getConfig());
        getServer().getPluginManager().registerEvents(this, this);
        if (this.config.multiworld) {
            this.multiworldInitTask = getServer().getScheduler().runTaskTimer(this, this::tryInitMultiworld, 1L, 40L);
        } else {
            this.world = Bukkit.getWorld(this.config.worldName);
            if (this.world == null) {
                getLogger().severe("World not found: " + this.config.worldName);
                getServer().getPluginManager().disablePlugin(this);
                return;
            }
            configureWorld(this.world);
            prepareSingleworldChunks();
            startChunkGeneration("singleworld-cells", this::finishSingleworldSetup);
        }
        getServer().getScheduler().runTaskTimer(this, this::tickBench, 1L, 1L);
        getLogger().info("Bench plugin ready; waiting for players to join.");
    }

    @Override
    public void onDisable() {
        if (this.benchCompleted && !this.summaryWritten && !this.samples.isEmpty()) {
            writeSummary();
        }
    }

    @EventHandler
    public void onPlayerJoin(final PlayerJoinEvent event) {
        final Player player = event.getPlayer();
        if (this.config.multiworld) {
            handleMultiworldJoin(player);
        } else if (this.cellsReady) {
            handleSingleworldJoin(player);
        }
        maybeStartRun();
    }

    private void handleSingleworldJoin(final Player player) {
        final BenchCell cell = assignCell(player);
        if (cell != null && this.config.teleportOnJoin) {
            player.teleport(cell.playerSpot);
            player.setGameMode(GameMode.SURVIVAL);
            player.setInvulnerable(true);
            player.setCollidable(false);
        }
    }

    private void handleMultiworldJoin(final Player player) {
        final PlayerSlot slot = assignSlot(player);
        if (slot != null && this.config.teleportOnJoin) {
            player.teleport(slot.playerSpot);
            player.setGameMode(GameMode.SURVIVAL);
            player.setCollidable(false);
            applyResistance(player, this.config.invulnerablePlayers);
        }
        maybeStartRun();
    }

    @EventHandler
    public void onPlayerQuit(final PlayerQuitEvent event) {
        this.cellByPlayer.remove(event.getPlayer().getUniqueId());
        this.slotByPlayer.remove(event.getPlayer().getUniqueId());
    }

    private void configureWorld(final World targetWorld) {
        targetWorld.setDifficulty(Difficulty.HARD);
        targetWorld.setGameRule(GameRule.DO_DAYLIGHT_CYCLE, false);
        targetWorld.setGameRule(GameRule.DO_MOB_SPAWNING, true);
        targetWorld.setGameRule(GameRule.DO_WEATHER_CYCLE, false);
        targetWorld.setGameRule(GameRule.KEEP_INVENTORY, true);
        targetWorld.setGameRule(GameRule.DISABLE_RAIDS, true);
        targetWorld.setTime(1000L);
    }

    private void resetChunkQueue() {
        this.chunkQueue.clear();
        this.queuedChunks.clear();
    }

    private void enqueueChunk(final World targetWorld, final int chunkX, final int chunkZ) {
        final Set<Long> seen = this.queuedChunks.computeIfAbsent(targetWorld.getUID(), key -> new HashSet<>());
        final long packed = (((long) chunkX) << 32) ^ (chunkZ & 0xffffffffL);
        if (seen.add(packed)) {
            this.chunkQueue.addLast(new ChunkRequest(targetWorld, chunkX, chunkZ));
        }
    }

    private void enqueueChunksAround(
        final World targetWorld,
        final int centerBlockX,
        final int centerBlockZ,
        final int radiusBlocks
    ) {
        enqueueChunks(
            targetWorld,
            centerBlockX - radiusBlocks,
            centerBlockX + radiusBlocks,
            centerBlockZ - radiusBlocks,
            centerBlockZ + radiusBlocks
        );
    }

    private void enqueueChunks(
        final World targetWorld,
        final int minBlockX,
        final int maxBlockX,
        final int minBlockZ,
        final int maxBlockZ
    ) {
        final int minChunkX = Math.min(minBlockX, maxBlockX) >> 4;
        final int maxChunkX = Math.max(minBlockX, maxBlockX) >> 4;
        final int minChunkZ = Math.min(minBlockZ, maxBlockZ) >> 4;
        final int maxChunkZ = Math.max(minBlockZ, maxBlockZ) >> 4;
        for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                enqueueChunk(targetWorld, chunkX, chunkZ);
            }
        }
    }

    private void startChunkGeneration(final String label, final Runnable onComplete) {
        if (this.chunkQueue.isEmpty()) {
            onComplete.run();
            return;
        }
        if (this.chunkGenTask != null) {
            this.chunkGenTask.cancel();
        }
        this.chunkGenLabel = label;
        this.chunkGenTotal = this.chunkQueue.size();
        this.chunkGenProcessed = 0;
        if (this.config.chunkGenLog) {
            getLogger().info("Chunk pregen start: " + label + " total=" + this.chunkGenTotal);
        }
        this.chunkGenTask = getServer().getScheduler().runTaskTimer(this, () -> {
            final int perTick = Math.max(1, this.config.chunkGenPerTick);
            for (int i = 0; i < perTick; i++) {
                final ChunkRequest next = this.chunkQueue.pollFirst();
                if (next == null) {
                    finishChunkGeneration(onComplete);
                    return;
                }
                next.world.getChunkAt(next.chunkX, next.chunkZ);
                this.chunkGenProcessed++;
                if (this.config.chunkGenLog && shouldLogChunk()) {
                    getLogger().info("Chunk pregen " + this.chunkGenLabel + ": "
                        + next.world.getName() + " " + next.chunkX + "," + next.chunkZ
                        + " (" + this.chunkGenProcessed + "/" + this.chunkGenTotal + ")");
                }
            }
            if (this.chunkQueue.isEmpty()) {
                finishChunkGeneration(onComplete);
            }
        }, 1L, 1L);
    }

    private boolean shouldLogChunk() {
        final int interval = Math.max(1, this.config.chunkGenLogInterval);
        return this.chunkGenProcessed % interval == 0 || this.chunkGenProcessed == this.chunkGenTotal;
    }

    private void finishChunkGeneration(final Runnable onComplete) {
        if (this.chunkGenTask != null) {
            this.chunkGenTask.cancel();
            this.chunkGenTask = null;
        }
        if (this.config.chunkGenLog) {
            getLogger().info("Chunk pregen done: " + this.chunkGenLabel + " total=" + this.chunkGenTotal);
        }
        onComplete.run();
    }

    private void prepareSingleworldChunks() {
        resetChunkQueue();
        final Location spawn = this.world.getSpawnLocation();
        for (int i = 0; i < this.config.cells; i++) {
            final int offsetX = (i % this.config.gridWidth) * this.config.cellSpacing;
            final int offsetZ = (i / this.config.gridWidth) * this.config.cellSpacing;
            final int originX = spawn.getBlockX() + offsetX;
            final int originZ = spawn.getBlockZ() + offsetZ;
            enqueueChunks(
                this.world,
                originX,
                originX + this.config.cellSize,
                originZ,
                originZ + this.config.cellSize
            );
        }
    }

    private void finishSingleworldSetup() {
        setupCells();
        this.cellsReady = true;
        applySingleworldToOnlinePlayers();
    }

    private void prepareMultiworld(final List<World> worlds) {
        resetChunkQueue();
        this.pendingSlots.clear();
        this.slots.clear();
        this.slotByPlayer.clear();
        this.nextSlotIndex = 0;
        this.villagesPlaced = false;
        this.villageSetupStarted = false;
        this.nextVillageIndex = 0;
        this.villagerBootstrapIndex = 0;
        final int playersPerWorld = this.config.playersPerWorld;
        final int gridWidth = Math.max(1, (int) Math.ceil(Math.sqrt(playersPerWorld)));
        final int preloadRadius = Math.max(
            16,
            Math.max(this.config.villagerSpawnRadius, this.config.villagerSyncRadius) + 16
        );
        for (int i = 0; i < playersPerWorld; i++) {
            final int col = i % gridWidth;
            final int row = i / gridWidth;
            for (int worldIndex = 0; worldIndex < worlds.size(); worldIndex++) {
                final World target = worlds.get(worldIndex);
                final Location spawn = target.getSpawnLocation();
                final int offsetX = col * this.config.playerSpacing;
                final int offsetZ = row * this.config.playerSpacing;
                final int baseX = spawn.getBlockX() + offsetX;
                final int baseZ = spawn.getBlockZ() + offsetZ;
                final int villageX = baseX + this.config.villageOffset;
                final int villageZ = baseZ + this.config.villageOffset;
                final long seed = this.config.layoutSeed + (worldIndex * 1000L) + i;
                this.pendingSlots.add(new PendingSlot(target, baseX, baseZ, villageX, villageZ, seed));
                enqueueChunksAround(target, baseX, baseZ, preloadRadius);
                enqueueChunksAround(target, villageX, villageZ, preloadRadius);
            }
        }
    }

    private void finishMultiworldSetup() {
        this.slots.clear();
        for (final PendingSlot pending : this.pendingSlots) {
            final int playerY = pending.world.getHighestBlockYAt(pending.baseX, pending.baseZ) + 1;
            final Location playerSpot = new Location(pending.world, pending.baseX + 0.5, playerY, pending.baseZ + 0.5);
            final int villageY = pending.world.getHighestBlockYAt(pending.villageX, pending.villageZ) + 1;
            final Location villageSpot = new Location(pending.world, pending.villageX + 0.5, villageY, pending.villageZ + 0.5);
            this.slots.add(new PlayerSlot(
                pending.world,
                playerSpot,
                villageSpot,
                this.config.villagerSpawnRadius,
                pending.seed
            ));
        }
        this.pendingSlots.clear();
        this.multiworldReady = true;
        if (this.multiworldInitTask != null) {
            this.multiworldInitTask.cancel();
            this.multiworldInitTask = null;
        }
        if (this.config.placeVillages) {
            scheduleVillageSetup();
        } else {
            this.villagesPlaced = true;
            markMultiworldReadyForPlayers();
        }
    }

    private void tryInitMultiworld() {
        if (this.multiworldReady || this.chunkGenTask != null) {
            return;
        }
        final List<World> worlds = new ArrayList<>();
        for (final String worldName : this.config.worldNames) {
            final World target = Bukkit.getWorld(worldName);
            if (target == null) {
                return;
            }
            worlds.add(target);
        }
        for (final World target : worlds) {
            configureWorld(target);
        }
        prepareMultiworld(worlds);
        startChunkGeneration("multiworld-spawn", this::finishMultiworldSetup);
    }

    private void applyMultiworldToOnlinePlayers() {
        for (final Player player : Bukkit.getOnlinePlayers()) {
            handleMultiworldJoin(player);
        }
        maybeStartRun();
    }

    private void applySingleworldToOnlinePlayers() {
        for (final Player player : Bukkit.getOnlinePlayers()) {
            handleSingleworldJoin(player);
        }
        maybeStartRun();
    }

    private void markMultiworldReadyForPlayers() {
        writeMultiworldMarker();
        applyMultiworldToOnlinePlayers();
        getLogger().info("Multiworld bench ready; waiting for players to join.");
    }

    private void writeMultiworldMarker() {
        final File outDir = getDataFolder();
        if (!outDir.exists() && !outDir.mkdirs()) {
            return;
        }
        final File marker = new File(outDir, "multiworld-ready.txt");
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(marker))) {
            writer.write("ready");
            writer.newLine();
            writer.write(Long.toString(System.currentTimeMillis()));
        } catch (IOException ex) {
            getLogger().log(Level.WARNING, "Failed to write multiworld marker", ex);
        }
    }

    private PlayerSlot assignSlot(final Player player) {
        PlayerSlot slot = this.slotByPlayer.get(player.getUniqueId());
        if (slot != null) {
            return slot;
        }
        if (this.slots.isEmpty()) {
            return null;
        }
        slot = this.slots.get(this.nextSlotIndex % this.slots.size());
        this.nextSlotIndex++;
        this.slotByPlayer.put(player.getUniqueId(), slot);
        return slot;
    }

    private void maybeStartRun() {
        if (this.started.get()) {
            return;
        }
        if (this.config.multiworld) {
            if (!this.multiworldReady) {
                return;
            }
            final int expected = this.config.playersPerWorld * Math.max(1, this.config.worldNames.size());
            if (this.slotByPlayer.size() < expected) {
                return;
            }
            if (this.config.placeVillages && !this.villagesPlaced) {
                return;
            }
        } else if (!this.cellsReady) {
            return;
        }
        if (this.started.compareAndSet(false, true)) {
            this.benchStartTick = this.tickCounter;
            this.phaseStartTick = this.tickCounter;
            this.benchCompleted = false;
            this.lastStatsMillis = System.currentTimeMillis();
            getLogger().info("Bench run started.");
        }
    }

    private void scheduleVillageSetup() {
        if (this.villageSetupStarted) {
            return;
        }
        this.villageSetupStarted = true;
        final long delay = Math.max(0L, this.config.villagePlaceDelayTicks);
        if (delay > 0L) {
            getServer().getScheduler().runTaskLater(this, this::startVillageSetup, delay);
        } else {
            startVillageSetup();
        }
    }

    private void startVillageSetup() {
        this.nextVillageIndex = 0;
        queueNextVillage();
    }

    private void queueNextVillage() {
        if (this.nextVillageIndex >= this.slots.size()) {
            startVillagerBootstrap();
            return;
        }
        final PlayerSlot slot = this.slots.get(this.nextVillageIndex);
        resetChunkQueue();
        final int preloadRadius = Math.max(
            this.config.villagePreloadRadius,
            Math.max(this.config.villagerSpawnRadius, this.config.villagerSyncRadius)
        );
        final int centerX = slot.villageSpot.getBlockX();
        final int centerZ = slot.villageSpot.getBlockZ();
        if (this.config.chunkGenLog) {
            getLogger().info("Queueing village pregen at " + slot.world.getName()
                + " center=" + centerX + "," + centerZ + " radius=" + preloadRadius);
        }
        enqueueChunksAround(slot.world, centerX, centerZ, preloadRadius);
        startChunkGeneration("village-" + (this.nextVillageIndex + 1) + "/" + this.slots.size(), () -> {
            placeVillage(slot);
            this.nextVillageIndex++;
            queueNextVillage();
        });
    }

    private void startVillagerBootstrap() {
        this.villagerBootstrapIndex = 0;
        getServer().getScheduler().runTaskTimer(this, task -> {
            if (this.villagerBootstrapIndex >= this.slots.size()) {
                task.cancel();
                this.villagesPlaced = true;
                markMultiworldReadyForPlayers();
                maybeStartRun();
                return;
            }
            final PlayerSlot slot = this.slots.get(this.villagerBootstrapIndex);
            ensureVillagers(slot);
            this.villagerBootstrapIndex++;
        }, 1L, 1L);
    }

    private void placeVillage(final PlayerSlot slot) {
        final World target = slot.world;
        final Location location = slot.villageSpot;
        final int blockX = location.getBlockX();
        final int blockY = location.getBlockY();
        final int blockZ = location.getBlockZ();
        target.getChunkAt(blockX >> 4, blockZ >> 4);
        final String dimensionKey = target.getKey().toString();
        final String command = "execute in " + dimensionKey + " run place structure minecraft:village_plains "
            + blockX + " " + blockY + " " + blockZ;
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command);
    }

    private void refreshEffects() {
        for (final Player player : Bukkit.getOnlinePlayers()) {
            applyResistance(player, this.config.invulnerablePlayers);
        }
        for (final PlayerSlot slot : this.slots) {
            for (final UUID id : slot.villagers) {
                final Entity entity = slot.world.getEntity(id);
                if (entity instanceof LivingEntity living && living.isValid()) {
                    applyResistance(living, this.config.invulnerableVillagers);
                }
            }
            if (this.config.scanNearbyVillagers) {
                syncNearbyVillagers(slot);
            }
        }
    }

    private void ensureVillagers(final PlayerSlot slot) {
        slot.villagers.removeIf(id -> !isAlive(slot.world, id));
        syncNearbyVillagers(slot);
        final int missing = this.config.villagersPerPlayer - slot.villagers.size();
        if (missing <= 0) {
            return;
        }
        for (int i = 0; i < missing; i++) {
            final Location spawn = slot.randomVillagerSpawn();
            final Villager villager = (Villager) slot.world.spawnEntity(spawn, EntityType.VILLAGER);
            villager.setProfession(Villager.Profession.NONE);
            villager.setVillagerLevel(1);
            villager.setRemoveWhenFarAway(false);
            villager.setPersistent(true);
            applyResistance(villager, this.config.invulnerableVillagers);
            slot.villagers.add(villager.getUniqueId());
        }
    }

    private void syncNearbyVillagers(final PlayerSlot slot) {
        final int radius = this.config.villagerSyncRadius;
        for (final Entity entity : slot.world.getNearbyEntities(
            slot.villageSpot,
            radius,
            radius,
            radius,
            candidate -> candidate instanceof Villager
        )) {
            final Villager villager = (Villager) entity;
            if (!slot.villagers.contains(villager.getUniqueId())) {
                slot.villagers.add(villager.getUniqueId());
            }
            applyResistance(villager, this.config.invulnerableVillagers);
        }
    }

    private void applyResistance(final LivingEntity entity, final boolean invulnerable) {
        entity.addPotionEffect(new PotionEffect(
            PotionEffectType.RESISTANCE,
            this.config.effectDurationTicks,
            this.config.effectAmplifier,
            true,
            false,
            false
        ));
        entity.setInvulnerable(invulnerable);
    }

    private void setupCells() {
        this.cells.clear();
        final Location spawn = this.world.getSpawnLocation();
        final int baseY = spawn.getBlockY();
        for (int i = 0; i < this.config.cells; i++) {
            final int offsetX = (i % this.config.gridWidth) * this.config.cellSpacing;
            final int offsetZ = (i / this.config.gridWidth) * this.config.cellSpacing;
            final int originX = spawn.getBlockX() + offsetX;
            final int originZ = spawn.getBlockZ() + offsetZ;
            final BenchCell cell = new BenchCell(i, originX, baseY, originZ);
            buildCell(cell);
            this.cells.add(cell);
        }
    }

    private BenchCell assignCell(final Player player) {
        BenchCell cell = this.cellByPlayer.get(player.getUniqueId());
        if (cell != null) {
            return cell;
        }
        if (this.cells.isEmpty()) {
            return null;
        }
        cell = this.cells.get(this.cellByPlayer.size() % this.cells.size());
        this.cellByPlayer.put(player.getUniqueId(), cell);
        return cell;
    }

    private void tickBench() {
        this.tickCounter++;
        if (!this.started.get()) {
            return;
        }
        if (this.config.multiworld) {
            if (!this.multiworldReady) {
                return;
            }
            if (this.tickCounter % this.config.effectRefreshTicks == 0L) {
                refreshEffects();
            }
            if (this.tickCounter % this.config.villagerMaintenanceTicks == 0L) {
                for (final PlayerSlot slot : this.slots) {
                    ensureVillagers(slot);
                }
            }
            final long runTicks = this.tickCounter - this.benchStartTick;
            if (runTicks >= this.config.warmupTicks
                && runTicks <= this.config.warmupTicks + this.config.sampleTicks
                && runTicks % this.config.sampleIntervalTicks == 0L) {
                recordSample();
            }
            if (runTicks == this.config.warmupTicks + this.config.sampleTicks) {
                this.benchCompleted = true;
                writeSummary();
            }
            maybeLogStats();
            return;
        }
        if (this.tickCounter - this.phaseStartTick >= this.config.phaseTicks) {
            togglePhase();
        }
        if (this.dayPhase && this.tickCounter % this.config.jobSiteRotationTicks == 0L) {
            for (final BenchCell cell : this.cells) {
                rotateJobSites(cell);
            }
        }
        if (this.tickCounter % this.config.entityMaintenanceTicks == 0L) {
            for (final BenchCell cell : this.cells) {
                ensureVillagers(cell);
                ensureHostiles(cell);
            }
        }
        if (this.tickCounter % this.config.hostileRetargetTicks == 0L) {
            for (final BenchCell cell : this.cells) {
                retargetHostiles(cell);
            }
        }
        final long runTicks = this.tickCounter - this.benchStartTick;
        if (runTicks >= this.config.warmupTicks
            && runTicks <= this.config.warmupTicks + this.config.sampleTicks
            && runTicks % this.config.sampleIntervalTicks == 0L) {
            recordSample();
        }
        if (runTicks == this.config.warmupTicks + this.config.sampleTicks) {
            this.benchCompleted = true;
            writeSummary();
        }
        maybeLogStats();
    }

    private void togglePhase() {
        this.dayPhase = !this.dayPhase;
        this.phaseStartTick = this.tickCounter;
        this.world.setTime(this.dayPhase ? 1000L : 13000L);
        getLogger().info("Bench phase switched to " + (this.dayPhase ? "day" : "night"));
    }

    private void maybeLogStats() {
        final long now = System.currentTimeMillis();
        if (now - this.lastStatsMillis < 5000L) {
            return;
        }
        this.lastStatsMillis = now;
        final double mspt = Bukkit.getServer().getAverageTickTime();
        final int villagers = countActiveVillagers();
        final int hostiles = countActiveHostiles();
        getLogger().info("Bench stats: mspt=" + String.format("%.2f", mspt)
            + " villagers=" + villagers + " hostiles=" + hostiles);
    }

    private int countActiveVillagers() {
        int count = 0;
        if (this.config.multiworld) {
            for (final PlayerSlot slot : this.slots) {
                for (final UUID id : slot.villagers) {
                    final Entity entity = slot.world.getEntity(id);
                    if (entity instanceof LivingEntity living && living.isValid()) {
                        count++;
                    }
                }
            }
            return count;
        }
        for (final BenchCell cell : this.cells) {
            for (final UUID id : cell.villagers) {
                if (isAlive(id)) {
                    count++;
                }
            }
        }
        return count;
    }

    private int countActiveHostiles() {
        if (this.config.multiworld) {
            return 0;
        }
        int count = 0;
        for (final BenchCell cell : this.cells) {
            for (final UUID id : cell.hostiles) {
                if (isAlive(id)) {
                    count++;
                }
            }
        }
        return count;
    }

    private void buildCell(final BenchCell cell) {
        final int size = this.config.cellSize;
        final int originX = cell.originX;
        final int originZ = cell.originZ;
        final int floorY = cell.baseY;
        fill(originX, floorY, originZ, originX + size, floorY, originZ + size, Material.GRASS_BLOCK);
        fill(originX, floorY + 1, originZ, originX + size, floorY + 4, originZ + size, Material.AIR);
        buildWalls(originX, floorY + 1, originZ, size);
        buildPlayerCage(cell);
        buildHostilePen(cell);
        buildWorkstations(cell);
        spawnInitialEntities(cell);
    }

    private void buildWalls(final int originX, final int baseY, final int originZ, final int size) {
        for (int x = originX; x <= originX + size; x++) {
            setBlock(x, baseY, originZ, Material.STONE_BRICKS);
            setBlock(x, baseY + 1, originZ, Material.STONE_BRICKS);
            setBlock(x, baseY, originZ + size, Material.STONE_BRICKS);
            setBlock(x, baseY + 1, originZ + size, Material.STONE_BRICKS);
        }
        for (int z = originZ; z <= originZ + size; z++) {
            setBlock(originX, baseY, z, Material.STONE_BRICKS);
            setBlock(originX, baseY + 1, z, Material.STONE_BRICKS);
            setBlock(originX + size, baseY, z, Material.STONE_BRICKS);
            setBlock(originX + size, baseY + 1, z, Material.STONE_BRICKS);
        }
    }

    private void buildPlayerCage(final BenchCell cell) {
        final int centerX = cell.originX + this.config.cellSize / 2;
        final int centerZ = cell.originZ + this.config.cellSize / 2;
        final int baseY = cell.baseY + 1;
        cell.playerSpot = new Location(this.world, centerX + 0.5, baseY + 1, centerZ + 0.5);
        fill(centerX - 1, baseY, centerZ - 1, centerX + 1, baseY + 2, centerZ + 1, Material.GLASS);
        fill(centerX, baseY, centerZ, centerX, baseY + 1, centerZ, Material.AIR);
    }

    private void buildHostilePen(final BenchCell cell) {
        final int originX = cell.originX + 4;
        final int originZ = cell.originZ + 4;
        final int size = this.config.cellSize - 8;
        final int baseY = cell.baseY + 1;
        for (int x = originX; x <= originX + size; x += 3) {
            setBlock(x, baseY, originZ + size / 3, Material.OAK_FENCE);
            setBlock(x, baseY + 1, originZ + size / 3, Material.OAK_FENCE);
        }
        fill(originX, baseY + 3, originZ, originX + size, baseY + 3, originZ + size, Material.STONE_SLAB);
    }

    private void buildWorkstations(final BenchCell cell) {
        final int pairs = this.config.villagersPerCell;
        final int spacing = 3;
        final int startX = cell.originX + 3;
        final int startZ = cell.originZ + 3;
        final int maxX = cell.originX + this.config.cellSize - 4;
        final int maxZ = cell.originZ + this.config.cellSize - 4;
        final int bedY = cell.baseY + 1;
        int placed = 0;
        int row = 0;
        final Random random = new Random(this.config.layoutSeed + cell.index);
        while (placed < pairs) {
            final int x = startX + (placed % Math.max(1, (maxX - startX) / spacing)) * spacing;
            final int z = startZ + row * spacing;
            if (z >= maxZ) {
                break;
            }
            placeBed(x, bedY, z);
            final Material jobMaterial = JOB_SITE_MATERIALS[placed % JOB_SITE_MATERIALS.length];
            final int jobX = Math.min(x + 1, maxX);
            final int jobZ = Math.min(z + 1, maxZ);
            setBlock(jobX, bedY, jobZ, jobMaterial);
            cell.jobSites.add(new JobSite(jobX, bedY, jobZ, jobMaterial, true));
            cell.villagerSpawns.add(new Location(this.world, x + 0.5, bedY + 1, z + 0.5));
            placed++;
            if (placed % Math.max(1, (maxX - startX) / spacing) == 0) {
                row++;
            }
            if (random.nextInt(5) == 0) {
                row++;
            }
        }
    }

    private void spawnInitialEntities(final BenchCell cell) {
        ensureVillagers(cell);
        ensureHostiles(cell);
    }

    private void ensureVillagers(final BenchCell cell) {
        cell.villagers.removeIf(id -> !isAlive(id));
        final int missing = this.config.villagersPerCell - cell.villagers.size();
        if (missing <= 0) {
            return;
        }
        for (int i = 0; i < missing; i++) {
            final Location spawn = cell.villagerSpawns.get((cell.villagers.size() + i) % cell.villagerSpawns.size());
            final Villager villager = (Villager) this.world.spawnEntity(spawn, EntityType.VILLAGER);
            villager.setProfession(Villager.Profession.NONE);
            villager.setVillagerLevel(1);
            villager.setRemoveWhenFarAway(false);
            villager.setPersistent(true);
            cell.villagers.add(villager.getUniqueId());
        }
    }

    private void ensureHostiles(final BenchCell cell) {
        cell.hostiles.removeIf(id -> !isAlive(id));
        final int missing = this.config.hostilesPerCell - cell.hostiles.size();
        if (missing <= 0) {
            return;
        }
        final ItemStack helmet = new ItemStack(Material.IRON_HELMET);
        for (int i = 0; i < missing; i++) {
            final Location spawn = cell.randomHostileSpawn(this.world);
            final LivingEntity entity = (LivingEntity) this.world.spawnEntity(spawn, EntityType.ZOMBIE);
            entity.setRemoveWhenFarAway(false);
            entity.setPersistent(true);
            entity.getEquipment().setHelmet(helmet);
            entity.getEquipment().setHelmetDropChance(0.0f);
            cell.hostiles.add(entity.getUniqueId());
        }
    }

    private void retargetHostiles(final BenchCell cell) {
        final Player target = pickPlayerForCell(cell).orElse(null);
        if (target == null) {
            return;
        }
        for (final UUID id : cell.hostiles) {
            final Entity entity = this.world.getEntity(id);
            if (entity instanceof Mob mob && mob.isValid()) {
                mob.setTarget(target);
            }
        }
    }

    private Optional<Player> pickPlayerForCell(final BenchCell cell) {
        for (final Map.Entry<UUID, BenchCell> entry : this.cellByPlayer.entrySet()) {
            if (entry.getValue() == cell) {
                final Player player = Bukkit.getPlayer(entry.getKey());
                if (player != null && player.isOnline()) {
                    return Optional.of(player);
                }
            }
        }
        return Optional.empty();
    }

    private void rotateJobSites(final BenchCell cell) {
        if (cell.jobSites.isEmpty()) {
            return;
        }
        final int batch = Math.max(1, cell.jobSites.size() / 5);
        for (int i = 0; i < batch; i++) {
            final int index = (cell.jobSiteCursor + i) % cell.jobSites.size();
            final JobSite site = cell.jobSites.get(index);
            if (site.active) {
                setBlock(site.x, site.y, site.z, Material.AIR);
                site.active = false;
            } else {
                setBlock(site.x, site.y, site.z, site.material);
                site.active = true;
            }
        }
        cell.jobSiteCursor = (cell.jobSiteCursor + batch) % cell.jobSites.size();
    }

    private void recordSample() {
        final double mspt = Bukkit.getServer().getAverageTickTime();
        final double tps = Bukkit.getServer().getTPS()[0];
        int villagers = 0;
        int hostiles = 0;
        if (this.config.multiworld) {
            for (final PlayerSlot slot : this.slots) {
                villagers += slot.villagers.size();
            }
        } else {
            for (final BenchCell cell : this.cells) {
                villagers += cell.villagers.size();
                hostiles += cell.hostiles.size();
            }
        }
        this.samples.add(new Sample(this.tickCounter, this.dayPhase, mspt, tps, villagers, hostiles));
    }

    private void writeSummary() {
        if (this.samples.isEmpty() || this.summaryWritten) {
            return;
        }
        final BenchStats overall = BenchStats.fromSamples(this.samples);
        final BenchStats dayStats = BenchStats.fromSamples(filterSamples(true));
        final BenchStats nightStats = BenchStats.fromSamples(filterSamples(false));
        final File outDir = getDataFolder();
        if (!outDir.exists() && !outDir.mkdirs()) {
            getLogger().warning("Failed to create bench output directory: " + outDir.getAbsolutePath());
            return;
        }
        writeCsv(new File(outDir, "bench-samples.csv"), this.samples);
        writeJson(new File(outDir, "bench-summary.json"), overall, dayStats, nightStats);
        this.summaryWritten = true;
        getLogger().info("Bench summary written to " + new File(outDir, "bench-summary.json").getAbsolutePath());
    }

    private List<Sample> filterSamples(final boolean day) {
        final List<Sample> filtered = new ArrayList<>();
        for (final Sample sample : this.samples) {
            if (sample.day == day) {
                filtered.add(sample);
            }
        }
        return filtered;
    }

    private void writeCsv(final File file, final List<Sample> values) {
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(file))) {
            writer.write("tick,phase,mspt,tps,villagers,hostiles");
            writer.newLine();
            for (final Sample sample : values) {
                writer.write(sample.tick + "," + (sample.day ? "day" : "night") + ","
                    + sample.mspt + "," + sample.tps + "," + sample.villagers + "," + sample.hostiles);
                writer.newLine();
            }
        } catch (IOException ex) {
            getLogger().log(Level.WARNING, "Failed to write bench csv", ex);
        }
    }

    private void writeJson(final File file, final BenchStats overall, final BenchStats day, final BenchStats night) {
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(file))) {
            writer.write("{");
            writer.newLine();
            writer.write("  \"samples\": " + overall.samples + ",");
            writer.newLine();
            writer.write("  \"avgMspt\": " + overall.avgMspt + ",");
            writer.newLine();
            writer.write("  \"p95Mspt\": " + overall.p95Mspt + ",");
            writer.newLine();
            writer.write("  \"avgTps\": " + overall.avgTps + ",");
            writer.newLine();
            writer.write("  \"avgVillagers\": " + overall.avgVillagers + ",");
            writer.newLine();
            writer.write("  \"avgHostiles\": " + overall.avgHostiles + ",");
            writer.newLine();
            writer.write("  \"day\": " + day.toJson() + ",");
            writer.newLine();
            writer.write("  \"night\": " + night.toJson());
            writer.newLine();
            writer.write("}");
        } catch (IOException ex) {
            getLogger().log(Level.WARNING, "Failed to write bench summary", ex);
        }
    }

    private boolean isAlive(final UUID id) {
        final Entity entity = this.world.getEntity(id);
        return entity != null && entity.isValid();
    }

    private boolean isAlive(final World target, final UUID id) {
        final Entity entity = target.getEntity(id);
        return entity != null && entity.isValid();
    }

    private void placeBed(final int x, final int y, final int z) {
        final Block foot = this.world.getBlockAt(x, y, z);
        final Block head = this.world.getBlockAt(x + 1, y, z);
        final Bed footData = (Bed) Bukkit.createBlockData(Material.RED_BED);
        footData.setFacing(org.bukkit.block.BlockFace.EAST);
        footData.setPart(Bed.Part.FOOT);
        foot.setBlockData(footData, false);
        final Bed headData = (Bed) Bukkit.createBlockData(Material.RED_BED);
        headData.setFacing(org.bukkit.block.BlockFace.EAST);
        headData.setPart(Bed.Part.HEAD);
        head.setBlockData(headData, false);
    }

    private void fill(final int minX, final int minY, final int minZ, final int maxX, final int maxY, final int maxZ, final Material material) {
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    setBlock(x, y, z, material);
                }
            }
        }
    }

    private void setBlock(final int x, final int y, final int z, final Material material) {
        final Block block = this.world.getBlockAt(x, y, z);
        if (block.getType() != material) {
            block.setType(material, false);
        }
    }

    private static final class ChunkRequest {
        private final World world;
        private final int chunkX;
        private final int chunkZ;

        private ChunkRequest(final World world, final int chunkX, final int chunkZ) {
            this.world = world;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
        }
    }

    private static final class PendingSlot {
        private final World world;
        private final int baseX;
        private final int baseZ;
        private final int villageX;
        private final int villageZ;
        private final long seed;

        private PendingSlot(
            final World world,
            final int baseX,
            final int baseZ,
            final int villageX,
            final int villageZ,
            final long seed
        ) {
            this.world = world;
            this.baseX = baseX;
            this.baseZ = baseZ;
            this.villageX = villageX;
            this.villageZ = villageZ;
            this.seed = seed;
        }
    }

    private static final class BenchCell {
        private final int index;
        private final int originX;
        private final int baseY;
        private final int originZ;
        private final List<Location> villagerSpawns = new ArrayList<>();
        private final List<JobSite> jobSites = new ArrayList<>();
        private final List<UUID> villagers = new ArrayList<>();
        private final List<UUID> hostiles = new ArrayList<>();
        private final Random hostileRandom;
        private int jobSiteCursor;
        private Location playerSpot;

        private BenchCell(final int index, final int originX, final int baseY, final int originZ) {
            this.index = index;
            this.originX = originX;
            this.baseY = baseY;
            this.originZ = originZ;
            this.hostileRandom = new Random(1000L + index);
        }

        private Location randomHostileSpawn(final World world) {
            final int x = this.originX + 5 + this.hostileRandom.nextInt(10);
            final int z = this.originZ + 5 + this.hostileRandom.nextInt(10);
            return new Location(world, x + 0.5, this.baseY + 1, z + 0.5);
        }
    }

    private static final class PlayerSlot {
        private final World world;
        private final Location playerSpot;
        private final Location villageSpot;
        private final int villagerSpawnRadius;
        private final List<UUID> villagers = new ArrayList<>();
        private final Random random;

        private PlayerSlot(
            final World world,
            final Location playerSpot,
            final Location villageSpot,
            final int villagerSpawnRadius,
            final long seed
        ) {
            this.world = world;
            this.playerSpot = playerSpot;
            this.villageSpot = villageSpot;
            this.villagerSpawnRadius = villagerSpawnRadius;
            this.random = new Random(seed);
        }

        private Location randomVillagerSpawn() {
            final double angle = this.random.nextDouble() * Math.PI * 2.0;
            final double radius = this.random.nextDouble() * this.villagerSpawnRadius;
            final int baseX = this.villageSpot.getBlockX();
            final int baseZ = this.villageSpot.getBlockZ();
            final int x = baseX + (int) Math.round(Math.cos(angle) * radius);
            final int z = baseZ + (int) Math.round(Math.sin(angle) * radius);
            this.world.getChunkAt(x >> 4, z >> 4);
            final int y = this.world.getHighestBlockYAt(x, z) + 1;
            return new Location(this.world, x + 0.5, y, z + 0.5);
        }
    }

    private static final class JobSite {
        private final int x;
        private final int y;
        private final int z;
        private final Material material;
        private boolean active;

        private JobSite(final int x, final int y, final int z, final Material material, final boolean active) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.material = material;
            this.active = active;
        }
    }

    private static final class Sample {
        private final long tick;
        private final boolean day;
        private final double mspt;
        private final double tps;
        private final int villagers;
        private final int hostiles;

        private Sample(final long tick, final boolean day, final double mspt, final double tps, final int villagers, final int hostiles) {
            this.tick = tick;
            this.day = day;
            this.mspt = mspt;
            this.tps = tps;
            this.villagers = villagers;
            this.hostiles = hostiles;
        }
    }

    private static final class BenchStats {
        private final int samples;
        private final double avgMspt;
        private final double avgTps;
        private final double avgVillagers;
        private final double avgHostiles;
        private final double p95Mspt;

        private BenchStats(final int samples, final double avgMspt, final double avgTps, final double avgVillagers, final double avgHostiles, final double p95Mspt) {
            this.samples = samples;
            this.avgMspt = avgMspt;
            this.avgTps = avgTps;
            this.avgVillagers = avgVillagers;
            this.avgHostiles = avgHostiles;
            this.p95Mspt = p95Mspt;
        }

        private static BenchStats fromSamples(final List<Sample> samples) {
            if (samples.isEmpty()) {
                return new BenchStats(0, 0.0, 0.0, 0.0, 0.0, 0.0);
            }
            double mspt = 0.0;
            double tps = 0.0;
            double villagers = 0.0;
            double hostiles = 0.0;
            final List<Double> msptValues = new ArrayList<>(samples.size());
            for (final Sample sample : samples) {
                mspt += sample.mspt;
                tps += sample.tps;
                villagers += sample.villagers;
                hostiles += sample.hostiles;
                msptValues.add(sample.mspt);
            }
            msptValues.sort(Comparator.naturalOrder());
            final int index = Math.min(msptValues.size() - 1, (int) Math.ceil(msptValues.size() * 0.95) - 1);
            final double p95 = msptValues.get(Math.max(0, index));
            final int count = samples.size();
            return new BenchStats(
                count,
                mspt / count,
                tps / count,
                villagers / count,
                hostiles / count,
                p95
            );
        }

        private String toJson() {
            return "{"
                + "\"samples\": " + this.samples + ", "
                + "\"avgMspt\": " + this.avgMspt + ", "
                + "\"p95Mspt\": " + this.p95Mspt + ", "
                + "\"avgTps\": " + this.avgTps + ", "
                + "\"avgVillagers\": " + this.avgVillagers + ", "
                + "\"avgHostiles\": " + this.avgHostiles
                + "}";
        }
    }

    private static final class BenchConfig {
        private final String worldName;
        private final boolean multiworld;
        private final List<String> worldNames;
        private final int cells;
        private final int gridWidth;
        private final int villagersPerCell;
        private final int hostilesPerCell;
        private final int cellSize;
        private final int cellSpacing;
        private final int playersPerWorld;
        private final int playerSpacing;
        private final int villagersPerPlayer;
        private final int villagerSpawnRadius;
        private final boolean placeVillages;
        private final int villageOffset;
        private final int effectAmplifier;
        private final int effectDurationTicks;
        private final long effectRefreshTicks;
        private final long villagerMaintenanceTicks;
        private final long villagePlaceDelayTicks;
        private final boolean invulnerablePlayers;
        private final boolean invulnerableVillagers;
        private final boolean scanNearbyVillagers;
        private final int villagerSyncRadius;
        private final int villagePreloadRadius;
        private final int chunkGenPerTick;
        private final boolean chunkGenLog;
        private final int chunkGenLogInterval;
        private final long layoutSeed;
        private final long warmupTicks;
        private final long sampleTicks;
        private final long sampleIntervalTicks;
        private final long phaseTicks;
        private final long jobSiteRotationTicks;
        private final long hostileRetargetTicks;
        private final long entityMaintenanceTicks;
        private final boolean teleportOnJoin;

        private BenchConfig(
            final String worldName,
            final boolean multiworld,
            final List<String> worldNames,
            final int cells,
            final int villagersPerCell,
            final int hostilesPerCell,
            final int cellSize,
            final int cellSpacing,
            final int playersPerWorld,
            final int playerSpacing,
            final int villagersPerPlayer,
            final int villagerSpawnRadius,
            final boolean placeVillages,
            final int villageOffset,
            final int effectAmplifier,
            final int effectDurationTicks,
            final long effectRefreshTicks,
            final long villagerMaintenanceTicks,
            final long villagePlaceDelayTicks,
            final boolean invulnerablePlayers,
            final boolean invulnerableVillagers,
            final boolean scanNearbyVillagers,
            final int villagerSyncRadius,
            final int villagePreloadRadius,
            final int chunkGenPerTick,
            final boolean chunkGenLog,
            final int chunkGenLogInterval,
            final long layoutSeed,
            final long warmupTicks,
            final long sampleTicks,
            final long sampleIntervalTicks,
            final long phaseTicks,
            final long jobSiteRotationTicks,
            final long hostileRetargetTicks,
            final long entityMaintenanceTicks,
            final boolean teleportOnJoin
        ) {
            this.worldName = Objects.requireNonNull(worldName, "worldName");
            this.multiworld = multiworld;
            this.worldNames = List.copyOf(worldNames);
            this.cells = Math.max(1, cells);
            this.gridWidth = Math.max(1, (int) Math.ceil(Math.sqrt(this.cells)));
            this.villagersPerCell = Math.max(1, villagersPerCell);
            this.hostilesPerCell = Math.max(1, hostilesPerCell);
            this.cellSize = Math.max(32, cellSize);
            this.cellSpacing = Math.max(this.cellSize + 16, cellSpacing);
            this.playersPerWorld = Math.max(1, playersPerWorld);
            this.playerSpacing = Math.max(32, playerSpacing);
            this.villagersPerPlayer = Math.max(1, villagersPerPlayer);
            this.villagerSpawnRadius = Math.max(4, villagerSpawnRadius);
            this.placeVillages = placeVillages;
            this.villageOffset = Math.max(8, villageOffset);
            this.effectAmplifier = Math.max(0, effectAmplifier);
            this.effectDurationTicks = Math.max(200, effectDurationTicks);
            this.effectRefreshTicks = Math.max(20L, effectRefreshTicks);
            this.villagerMaintenanceTicks = Math.max(20L, villagerMaintenanceTicks);
            this.villagePlaceDelayTicks = Math.max(0L, villagePlaceDelayTicks);
            this.invulnerablePlayers = invulnerablePlayers;
            this.invulnerableVillagers = invulnerableVillagers;
            this.scanNearbyVillagers = scanNearbyVillagers;
            this.villagerSyncRadius = Math.max(this.villagerSpawnRadius, villagerSyncRadius);
            this.villagePreloadRadius = Math.max(16, villagePreloadRadius);
            this.chunkGenPerTick = Math.max(1, chunkGenPerTick);
            this.chunkGenLog = chunkGenLog;
            this.chunkGenLogInterval = Math.max(1, chunkGenLogInterval);
            this.layoutSeed = layoutSeed;
            this.warmupTicks = Math.max(0L, warmupTicks);
            this.sampleTicks = Math.max(0L, sampleTicks);
            this.sampleIntervalTicks = Math.max(1L, sampleIntervalTicks);
            this.phaseTicks = Math.max(1L, phaseTicks);
            this.jobSiteRotationTicks = Math.max(1L, jobSiteRotationTicks);
            this.hostileRetargetTicks = Math.max(1L, hostileRetargetTicks);
            this.entityMaintenanceTicks = Math.max(1L, entityMaintenanceTicks);
            this.teleportOnJoin = teleportOnJoin;
        }

        private static BenchConfig from(final FileConfiguration config) {
            final String mode = config.getString("mode", "single");
            final boolean multiworld = mode != null && mode.equalsIgnoreCase("multiworld");
            List<String> worldNames = config.getStringList("worlds");
            if (worldNames.isEmpty()) {
                worldNames = List.of(config.getString("world", "world"));
            }
            final int villagerSpawnRadius = config.getInt("villager-spawn-radius", 12);
            return new BenchConfig(
                config.getString("world", "world"),
                multiworld,
                worldNames,
                config.getInt("cells", 10),
                config.getInt("villagers-per-cell", 40),
                config.getInt("hostiles-per-cell", 40),
                config.getInt("cell-size", 64),
                config.getInt("cell-spacing", 256),
                config.getInt("players-per-world", 10),
                config.getInt("player-spacing", 128),
                config.getInt("villagers-per-player", 20),
                villagerSpawnRadius,
                config.getBoolean("place-villages", true),
                config.getInt("village-offset", 24),
                config.getInt("effect-amplifier", 4),
                config.getInt("effect-duration-ticks", 24000),
                config.getLong("effect-refresh-ticks", 20L),
                config.getLong("villager-maintenance-ticks", 40L),
                config.getLong("village-place-delay-ticks", 200L),
                config.getBoolean("invulnerable-players", true),
                config.getBoolean("invulnerable-villagers", true),
                config.getBoolean("scan-nearby-villagers", true),
                config.getInt("villager-sync-radius", villagerSpawnRadius * 2),
                config.getInt("village-preload-radius", 96),
                config.getInt("chunk-gen-per-tick", 1),
                config.getBoolean("chunk-gen-log", false),
                config.getInt("chunk-gen-log-interval", 1),
                config.getLong("layout-seed", 424242L),
                config.getLong("warmup-ticks", 2400L),
                config.getLong("sample-ticks", 6000L),
                config.getLong("sample-interval-ticks", 100L),
                config.getLong("phase-ticks", 2400L),
                config.getLong("job-site-rotation-ticks", 20L),
                config.getLong("hostile-retarget-ticks", 20L),
                config.getLong("entity-maintenance-ticks", 100L),
                config.getBoolean("teleport-on-join", true)
            );
        }
    }
}
