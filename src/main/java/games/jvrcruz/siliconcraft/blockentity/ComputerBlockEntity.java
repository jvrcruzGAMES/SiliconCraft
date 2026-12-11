package games.jvrcruz.siliconcraft.blockentity;

import games.jvrcruz.siliconcraft.Siliconcraft;
import games.jvrcruz.siliconcraft.NetworkConfig;
import games.jvrcruz.siliconcraft.api.peripheral.ComputerPeripheral;
import games.jvrcruz.siliconcraft.compat.sable.SubLevelCoordinates;
import games.jvrcruz.siliconcraft.network.StopAudioPacket;

import games.jvrcruz.siliconcraft.block.ComputerBlock;
import games.jvrcruz.siliconcraft.data.SocData;
import games.jvrcruz.siliconcraft.init.ModBlockEntities;
import games.jvrcruz.siliconcraft.init.ModBlocks;
import games.jvrcruz.siliconcraft.menu.ComputerMenu;
import games.jvrcruz.siliconcraft.network.ClientFramebufferSync;
import games.jvrcruz.siliconcraft.network.PlayAudioPacket;
import games.jvrcruz.siliconcraft.network.SyncFramebufferPacket;
import games.jvrcruz.siliconcraft.network.FramebufferCodec;
import games.jvrcruz.siliconcraft.network.SyncTerminalPacket;
import games.jvrcruz.siliconcraft.vm.ActiveComputerSyncRegistry;
import games.jvrcruz.siliconcraft.vm.ComputerHost;
import games.jvrcruz.siliconcraft.vm.ComputerThreadManager;
import games.jvrcruz.siliconcraft.vm.PeripheralTickQueue;
import games.jvrcruz.siliconcraft.vm.VirtualCpu;
import games.jvrcruz.siliconcraft.vm.DriveStorage;
import games.jvrcruz.siliconcraft.vm.PeripheralBus;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.PacketDistributor;
import games.jvrcruz.siliconcraft.data.RamData;
import games.jvrcruz.siliconcraft.data.RomData;
import games.jvrcruz.siliconcraft.data.StorageData;
import games.jvrcruz.siliconcraft.init.ModDataComponents;
import games.jvrcruz.siliconcraft.init.ModItems;
import games.jvrcruz.siliconcraft.item.StorageItem;
import net.minecraft.world.Containers;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.jetbrains.annotations.Nullable;

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public class ComputerBlockEntity extends BlockEntity implements MenuProvider, ComputerHost {
    private SocData socData = SocData.EMPTY;
    private final VirtualCpu cpu = new VirtualCpu();
    private final ClientFramebufferSync clientFramebufferSync = new ClientFramebufferSync();
    private List<String> lastSyncedOutput = Collections.emptyList();
    private long displaySeq = 0L;
    private final Map<UUID, Long> syncedViewers = new HashMap<>();
    private byte[] onboardStorage = new byte[0];
    private @Nullable UUID onboardDriveId;
    private final Set<UUID> audioListeners = new HashSet<>();
    private record WrappedPeripheral(SerialNetwork.Endpoint endpoint, ComputerPeripheral peripheral) {}
    private final Map<Integer, WrappedPeripheral> wrappedPeripherals = new HashMap<>();
    private final SerialNetwork serialNetwork;
    private long peripheralSession;
    private final AtomicBoolean peripheralServiceQueued = new AtomicBoolean(false);

    // Inventory: 6 slots (0-1: NVMe storage drives max 1 each; 2-5: RAM modules max 1 each)
    public static final int STORAGE_SLOTS = 2;
    public static final int RAM_SLOTS = 8;
    public static final int HARDWARE_SLOTS = STORAGE_SLOTS + RAM_SLOTS;
    private final ItemStackHandler itemHandler = new ItemStackHandler(HARDWARE_SLOTS) {
        @Override
        public int getSlotLimit(int slot) {
            return 1;
        }

        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            if (slot == 0 || slot == 1) {
                return stack.is(ModItems.STORAGE.get());
            } else if (slot >= STORAGE_SLOTS && slot < HARDWARE_SLOTS) {
                return stack.is(ModItems.RAM.get());
            }
            return false;
        }

        @Override
        protected void onContentsChanged(int slot) {
            setChanged();
            recalculateHardwareCapabilities();
            if (level != null && !level.isClientSide) {
                level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), 3);
            }
        }
    };

    // Container data for syncing CPU registers:
    // 0: state (0=OFF, 1=RUNNING, 2=PAUSED, 3=HALTED, 4=ERROR)
    // 1: pc
    // 2: regA
    // 3: regB
    // 4: regC
    // 5: regD
    // 6: flagZ (0/1)
    // 7: flagS (0/1)
    // 8: cycles
    // 9: hasSoc (0/1)
    // 10: totalRam (effective)
    // 11: hasNvme (effective 0/1)
    // 12: totalStorage (effective)
    // 13: socRam (base bundled in SoC)
    protected final ContainerData dataAccess = new ContainerData() {
        @Override
        public int get(int index) {
            return switch (index) {
                case 0 -> cpu.getState().ordinal();
                case 1 -> cpu.getPc();
                case 2 -> cpu.getRegA();
                case 3 -> cpu.getRegB();
                case 4 -> cpu.getRegC();
                case 5 -> cpu.getRegD();
                case 6 -> cpu.isFlagZ() ? 1 : 0;
                case 7 -> cpu.isFlagS() ? 1 : 0;
                case 8 -> cpu.getCycles();
                case 9 -> socData != null && !socData.instructions().isEmpty() ? 1 : 0;
                case 10 -> getEffectiveRamCapacity();
                case 11 -> hasEffectiveNvme() ? 1 : 0;
                case 12 -> getEffectiveStorageCapacity();
                case 13 -> socData != null ? socData.ramCapacity() : 0;
                default -> 0;
            };
        }

        @Override
        public void set(int index, int value) {
            // Read-only from container data side
        }

        @Override
        public int getCount() {
            return 14;
        }
    };

    public ComputerBlockEntity(BlockPos pos, BlockState blockState) {
        super(ModBlockEntities.COMPUTER.get(), pos, blockState);
        serialNetwork = new SerialNetwork(pos);
        this.cpu.setTimeSupplier(ActiveComputerSyncRegistry::getServerGameTime);
        this.cpu.getPeripheralBus().setOnSubmitListener(this::enqueuePeripheralService);
    }

    public ItemStackHandler getItemHandler() {
        return itemHandler;
    }

    public SocData getSocData() {
        return socData;
    }

    public VirtualCpu getCpu() {
        return cpu;
    }

    public ClientFramebufferSync getClientFramebufferSync() {
        return clientFramebufferSync;
    }

    public ContainerData getDataAccess() {
        return dataAccess;
    }

    public int getEffectiveRamCapacity() {
        int ram = (socData != null ? socData.ramCapacity() : 0);
        for (int i = STORAGE_SLOTS; i < HARDWARE_SLOTS; i++) {
            ItemStack stack = itemHandler.getStackInSlot(i);
            if (!stack.isEmpty() && stack.is(ModItems.RAM.get())) {
                RamData rd = stack.get(ModDataComponents.RAM_DATA.get());
                ram += (rd != null ? rd.capacity() : RamData.MODULE_CAPACITY);
            }
        }
        return ram;
    }

    public boolean hasEffectiveNvme() {
        if (socData != null && socData.hasNvme()) return true;
        for (int i = 0; i <= 1; i++) {
            ItemStack stack = itemHandler.getStackInSlot(i);
            if (!stack.isEmpty() && stack.is(ModItems.STORAGE.get())) {
                StorageData sd = stack.get(ModDataComponents.STORAGE_DATA.get());
                if (sd != null && sd.isNvme()) return true;
            }
        }
        return false;
    }

    public int getEffectiveStorageCapacity() {
        int cap = socData != null ? StorageData.upgradedCapacity(socData.storageCapacity()) : 0;
        for (int i = 0; i <= 1; i++) {
            ItemStack stack = itemHandler.getStackInSlot(i);
            if (!stack.isEmpty() && stack.is(ModItems.STORAGE.get())) {
                StorageData sd = stack.get(ModDataComponents.STORAGE_DATA.get());
                cap += (sd != null ? sd.capacity() : StorageData.DRIVE_CAPACITY_KB);
            }
        }
        return cap;
    }

    public void recalculateHardwareCapabilities() {
        synchronized (cpu.getExecutionLock()) {
            cpu.updateHardware(getEffectiveRamCapacity(), hasEffectiveNvme(), getEffectiveStorageCapacity());
            if (!(level instanceof ServerLevel serverLevel)) return;

            int onboardKb = socData == null ? 0 : StorageData.upgradedCapacity(socData.storageCapacity());
            if (onboardKb > 0) {
                UUID id = onboardDriveId != null ? onboardDriveId : UUID.randomUUID();
                DriveStorage drive = openDrive(serverLevel, id, onboardStorage);
                if (drive != null) {
                    if (!id.equals(onboardDriveId) || onboardStorage.length > 0) setChanged();
                    onboardDriveId = id;
                    onboardStorage = new byte[0];
                }
                cpu.attachDrive(0, drive, drive == null ? 0 : (long) onboardKb * 1024);
            } else {
                cpu.attachDrive(0, null, 0);
            }

            for (int slot = 0; slot < STORAGE_SLOTS; slot++) {
                int index = slot + 1;
                ItemStack stack = itemHandler.getStackInSlot(slot);
                if (!stack.is(ModItems.STORAGE.get())) {
                    cpu.attachDrive(index, null, 0);
                    cpu.setDriveBinary(index, new byte[0]);
                    cpu.setDriveRomfs(index, new byte[0]);
                    continue;
                }

                int kb = stack.getOrDefault(ModDataComponents.STORAGE_DATA.get(), StorageData.DEFAULT).capacity();
                UUID id = StorageItem.getDriveId(stack);
                UUID backingId = id != null ? id : UUID.randomUUID();
                DriveStorage drive = openDrive(serverLevel, backingId, id == null ? StorageItem.getStorageBytes(stack) : new byte[0]);
                if (drive != null && id == null) {
                    StorageItem.setDriveId(stack, backingId);
                    setChanged();
                }
                cpu.attachDrive(index, drive, drive == null ? 0 : (long) kb * 1024);
                RomData rom = stack.get(ModDataComponents.ROM_DATA.get());
                cpu.setDriveBinary(index, rom != null ? rom.bytecode() : new byte[0]);
                cpu.setDriveRomfs(index, rom != null ? rom.romfs() : new byte[0]);
            }
        }
    }

    private DriveStorage openDrive(ServerLevel level, UUID id, byte[] legacy) {
        DriveStorage drive = DriveStorage.onDisk(level.getServer().getWorldPath(LevelResource.ROOT)
                .resolve("siliconcraft").resolve("drives").resolve(id + ".bin"));
        if (legacy.length > 0) {
            try {
                drive.write(0, legacy, legacy.length);
            } catch (UncheckedIOException e) {
                Siliconcraft.LOGGER.error("Could not migrate drive {} at {}", id, worldPosition, e);
                return null;
            }
        }
        return drive;
    }

    public void dropContents(Level level, BlockPos pos) {
        for (int i = 0; i < itemHandler.getSlots(); i++) {
            ItemStack stack = itemHandler.getStackInSlot(i);
            if (!stack.isEmpty()) {
                Containers.dropItemStack(level, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, stack);
                itemHandler.setStackInSlot(i, ItemStack.EMPTY);
            }
        }
    }

    public void installSoc(SocData data) {
        this.socData = data;
        this.cpu.configure(
                new HashSet<>(data.instructions()),
                getEffectiveRamCapacity(),
                data.bios(),
                hasEffectiveNvme(),
                getEffectiveStorageCapacity(),
                data.romfs()
        );
        recalculateHardwareCapabilities();
        if (level != null && !level.isClientSide && cpu.getState() == VirtualCpu.State.RUNNING) {
            cpu.getNetworkPort().setPolicy(NetworkConfig.policy());
            ComputerThreadManager.register(this);
            ActiveComputerSyncRegistry.register(this);
        }
        setChanged();
    }

    public void removeSoc() {
        this.socData = SocData.EMPTY;
        ComputerThreadManager.unregister(this);
        this.cpu.powerOff();
        this.cpu.setBiosRomfs(new byte[0]);
        this.cpu.setActiveRomfs(new byte[0]);
        stopAudio();
        if (level instanceof ServerLevel sl) {
            ActiveComputerSyncRegistry.register(this);
            if (getBlockState().getValue(ComputerBlock.POWERED)) {
                sl.setBlock(worldPosition, getBlockState().setValue(ComputerBlock.POWERED, false), 3);
            }
        } else {
            ActiveComputerSyncRegistry.unregister(this);
        }
        this.onboardStorage = new byte[0];
        this.onboardDriveId = null;
        recalculateHardwareCapabilities();
        setChanged();
    }

    public void syncTerminal(Level level, BlockPos pos, BlockState state) {
        if (level == null || level.isClientSide) return;
        List<String> currentOutput = cpu.getTerminalOutput();
        if (!currentOutput.equals(lastSyncedOutput)) {
            lastSyncedOutput = new ArrayList<>(currentOutput);
            setChanged();
            level.sendBlockUpdated(pos, state, state, 2);
            if (level instanceof ServerLevel serverLevel) {
                PacketDistributor.sendToPlayersTrackingChunk(
                        serverLevel,
                        new ChunkPos(pos),
                        new SyncTerminalPacket(pos, currentOutput)
                );
            }
        }
    }

    public void togglePower() {
        if (socData == null || socData.instructions().isEmpty()) {
            cpu.powerOff();
            ComputerThreadManager.unregister(this);
            ActiveComputerSyncRegistry.unregister(this);
            stopAudio();
            cpu.setTerminalOutput(List.of("[SYSTEM ERROR]", "No bootable SoC architecture installed!"));
            setChanged();
            if (level != null) {
                syncTerminal(level, worldPosition, getBlockState());
            }
            return;
        }

        cpu.togglePower();
        if (cpu.getState() == VirtualCpu.State.RUNNING) {
            cpu.getNetworkPort().setPolicy(NetworkConfig.policy());
            ComputerThreadManager.register(this);
            ActiveComputerSyncRegistry.register(this);
        } else {
            ComputerThreadManager.unregister(this);
            ActiveComputerSyncRegistry.unregister(this);
            stopAudio();
        }

        if (level != null) {
            boolean isRunning = (cpu.getState() == VirtualCpu.State.RUNNING);
            if (getBlockState().getValue(ComputerBlock.POWERED) != isRunning) {
                level.setBlock(worldPosition, getBlockState().setValue(ComputerBlock.POWERED, isRunning), 3);
            }
            syncTerminal(level, worldPosition, getBlockState());
            syncDisplayAndAudio(level, worldPosition);
        }
        setChanged();
    }

    public void resetCpu() {
        cpu.reset();
        setChanged();
        if (level != null && !level.isClientSide) {
            if (cpu.getState() == VirtualCpu.State.RUNNING) {
                ActiveComputerSyncRegistry.register(this);
            }
            syncTerminal(level, worldPosition, getBlockState());
            syncDisplayAndAudio(level, worldPosition);
        }
    }

    public void stepCpu() {
        cpu.step();
        setChanged();
        if (level != null && !level.isClientSide) {
            syncTerminal(level, worldPosition, getBlockState());
            syncDisplayAndAudio(level, worldPosition);
        }
    }


    public void stopAudio() {
        synchronized (cpu.getExecutionLock()) {
            cpu.clearAudioQueue();
        }
        if (level == null || level.isClientSide || !(level instanceof ServerLevel serverLevel)) return;

        StopAudioPacket packet = new StopAudioPacket(worldPosition);
        for (ServerPlayer player : serverLevel.players()) {
            if (audioListeners.contains(player.getUUID())
                    || player.containerMenu instanceof ComputerMenu menu && menu.getBlockEntity() == this) {
                PacketDistributor.sendToPlayer(player, packet);
            }
        }
        audioListeners.clear();
    }

    private void enqueuePeripheralService() {
        if (isRemoved() || level == null || level.isClientSide) {
            return;
        }
        if (peripheralServiceQueued.compareAndSet(false, true)) {
            PeripheralTickQueue.enqueue(this::runQueuedPeripheralService);
        }
    }

    private void runQueuedPeripheralService() {
        peripheralServiceQueued.set(false);
        if (isRemoved() || !(level instanceof ServerLevel serverLevel) || !serverLevel.isLoaded(worldPosition)) {
            return;
        }
        servicePeripheral(serverLevel);
        if (cpu.getPeripheralBus().pendingRequest() != null) {
            enqueuePeripheralService();
        }
    }

    public boolean tickSyncOnly(ServerLevel serverLevel, BlockPos pos, BlockState state) {
        if (cpu.getState() == VirtualCpu.State.RUNNING) {
            ComputerThreadManager.register(this);
            if (!state.getValue(ComputerBlock.POWERED)) {
                serverLevel.setBlock(pos, state.setValue(ComputerBlock.POWERED, true), 3);
            }
        } else {
            ComputerThreadManager.unregister(this);
            if (state.getValue(ComputerBlock.POWERED)) {
                serverLevel.setBlock(pos, state.setValue(ComputerBlock.POWERED, false), 3);
                stopAudio();
            }
        }
        BlockState currentState = serverLevel.getBlockState(pos);
        syncTerminal(serverLevel, pos, currentState);
        syncDisplayAndAudio(serverLevel, pos);
        return cpu.getState() == VirtualCpu.State.RUNNING || cpu.isFbDirty() || cpu.hasPendingAudio();
    }

    public void tick(Level level, BlockPos pos, BlockState state) {
        ActiveComputerSyncRegistry.updateServerGameTime(level.getGameTime());
        if (level instanceof ServerLevel serverLevel) {
            cpu.getNetworkPort().setPolicy(NetworkConfig.policy());
            servicePeripheral(serverLevel);
            tickSyncOnly(serverLevel, pos, state);
        }
    }

    private void servicePeripheral(ServerLevel level) {
        PeripheralBus bus = cpu.getPeripheralBus();
        PeripheralBus.Request request = bus.pendingRequest();
        if (request == null) {
            serialNetwork.cancelScan();
            return;
        }
        if (request.session() != peripheralSession) {
            wrappedPeripherals.clear();
            serialNetwork.reset();
            peripheralSession = request.session();
        }
        int port = request.side();
        boolean discovering = request.operation() == PeripheralBus.Operation.SCAN;
        if (port < 0 && !discovering) {
            bus.complete(request, PeripheralBus.FAILED, 0);
            return;
        }

        try {
            if (discovering || port >= SerialNetwork.FIRST_WIRED_PORT) {
                if (!serialNetwork.advance(level)) return;
                wrappedPeripherals.keySet().removeIf(address -> address >= SerialNetwork.FIRST_WIRED_PORT
                        && serialNetwork.endpoint(address) == null);
                if (discovering) {
                    bus.complete(request, PeripheralBus.OK, serialNetwork.nextPort(port));
                    return;
                }
            }

            SerialNetwork.Endpoint endpoint = serialNetwork.endpoint(port);
            ComputerPeripheral peripheral = endpoint == null ? null : serialNetwork.resolve(level, endpoint);
            WrappedPeripheral wrappedDevice = wrappedPeripherals.get(port);
            if (wrappedDevice != null && (wrappedDevice.peripheral() != peripheral || !wrappedDevice.endpoint().equals(endpoint))) {
                wrappedPeripherals.remove(port);
            }
            if (peripheral == null) {
                bus.complete(request, PeripheralBus.MISSING, 0);
                return;
            }

            boolean automatic = peripheral.autoWrap();
            boolean wrapped = automatic || wrappedPeripherals.containsKey(port);
            switch (request.operation()) {
                case INFO -> {
                    int flags = PeripheralBus.PRESENT;
                    if (wrapped) flags |= PeripheralBus.WRAPPED;
                    if (automatic) flags |= PeripheralBus.AUTOMATIC;
                    bus.complete(request, PeripheralBus.OK, flags);
                }
                case WRAP -> {
                    if (!automatic) {
                        wrappedPeripherals.put(port, new WrappedPeripheral(endpoint, peripheral));
                    }
                    bus.complete(request, PeripheralBus.OK, 1);
                }
                case CALL, CALL_STRING -> {
                    if (!wrapped) {
                        bus.complete(request, PeripheralBus.UNWRAPPED, 0);
                        return;
                    }
                    if (bus.pendingRequest() != request) return;
                    var context = new ComputerPeripheral.Context(level, worldPosition, endpoint.pos(), endpoint.face());
                    var result = request.operation() == PeripheralBus.Operation.CALL_STRING
                            ? peripheral.invokeString(context, request.method(), request.text(), request.arg1())
                            : peripheral.invoke(context, request.method(), request.arg0(), request.arg1());
                    if (result.isEmpty()) {
                        bus.complete(request, PeripheralBus.UNSUPPORTED, 0);
                    } else {
                        var response = result.get();
                        if (response.text().length() > PeripheralBus.MAX_TEXT_RESULT) {
                            bus.complete(request, PeripheralBus.FAILED, 0);
                        } else {
                            bus.complete(request, PeripheralBus.OK, response.value(), response.text());
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            serialNetwork.cancelScan();
            Siliconcraft.LOGGER.debug("Peripheral request on port {} failed at {}", port, worldPosition, e);
            bus.complete(request, PeripheralBus.FAILED, 0);
        }
    }

    @Override
    public void tickAsyncCpu(int cycles) {
        if (cpu.getState() != VirtualCpu.State.RUNNING) {
            return;
        }
        cpu.tickAsync(cycles, ComputerThreadManager.SLICE_PARK_NANOS);
    }

    @Override
    public void onCpuStoppedAsync() {
        ActiveComputerSyncRegistry.register(this);
    }

    @Override
    public void onLoad() {
        super.onLoad();
        if (level != null && !level.isClientSide) {
            ActiveComputerSyncRegistry.updateServerGameTime(level.getGameTime());
            recalculateHardwareCapabilities();
            cpu.getNetworkPort().setPolicy(NetworkConfig.policy());
            if (cpu.getState() == VirtualCpu.State.RUNNING) {
                ComputerThreadManager.register(this);
                ActiveComputerSyncRegistry.register(this);
            } else if (getBlockState().getValue(ComputerBlock.POWERED) || cpu.isFbDirty() || cpu.hasPendingAudio()) {
                ActiveComputerSyncRegistry.register(this);
            }
            if (cpu.getPeripheralBus().pendingRequest() != null) {
                enqueuePeripheralService();
            }
        }
    }

    @Override
    public void setRemoved() {
        super.setRemoved();
        ComputerThreadManager.unregister(this);
        ActiveComputerSyncRegistry.unregister(this);
        peripheralServiceQueued.set(false);
        syncedViewers.clear();
        clientFramebufferSync.reset();
        cpu.getNetworkPort().reset();
        cpu.getPeripheralBus().reset();
        wrappedPeripherals.clear();
        serialNetwork.reset();
        stopAudio();
    }

    @Override
    public void onChunkUnloaded() {
        super.onChunkUnloaded();
        ComputerThreadManager.unregister(this);
        ActiveComputerSyncRegistry.unregister(this);
        peripheralServiceQueued.set(false);
        syncedViewers.clear();
        clientFramebufferSync.reset();
        cpu.getNetworkPort().reset();
        cpu.getPeripheralBus().reset();
        wrappedPeripherals.clear();
        serialNetwork.reset();
        stopAudio();
    }

    private void syncDisplayAndAudio(Level level, BlockPos pos) {
        if (level == null || level.isClientSide || !(level instanceof ServerLevel serverLevel)) return;

        syncDisplayToViewers(serverLevel, pos);

        // Process audio buffer
        byte[] audioSamples = cpu.pollAudioSamples();
        if (audioSamples != null && audioSamples.length > 0) {
            // Check for adjacent Speaker block
            BlockPos speakerPos = null;
            for (Direction dir : Direction.values()) {
                BlockPos neighbor = pos.relative(dir);
                LevelChunk chunk = SerialNetwork.loadedChunk(serverLevel, pos, neighbor);
                if (chunk != null && chunk.getBlockState(neighbor).is(ModBlocks.SPEAKER.get())) {
                    speakerPos = neighbor;
                    break;
                }
            }

            if (speakerPos != null) {
                broadcastSpeakerAudio(serverLevel, speakerPos, audioSamples);
            } else {
                // No speaker: Audio plays ONLY on computer screen (players with screen open)
                for (ServerPlayer player : serverLevel.players()) {
                    if (player.containerMenu instanceof ComputerMenu cMenu && cMenu.getBlockEntity() == this) {
                        sendAudio(player, new PlayAudioPacket(pos, pos, audioSamples, 8000, false));
                    }
                }
            }
        }
    }

    private List<ServerPlayer> findDisplayViewers(ServerLevel serverLevel) {
        return serverLevel.players().stream()
                .filter(player -> player.containerMenu instanceof ComputerMenu menu && menu.getBlockEntity() == this)
                .toList();
    }

    private void syncDisplayToViewers(ServerLevel serverLevel, BlockPos pos) {
        List<ServerPlayer> viewers = findDisplayViewers(serverLevel);
        if (viewers.isEmpty()) {
            syncedViewers.clear();
            cpu.clearPendingDisplayDelta();
            return;
        }

        Set<UUID> activeIds = new HashSet<>(viewers.size());
        for (ServerPlayer player : viewers) {
            activeIds.add(player.getUUID());
        }
        syncedViewers.keySet().retainAll(activeIds);

        boolean hasUnsyncedViewer = false;
        for (ServerPlayer player : viewers) {
            Long viewerSeq = syncedViewers.get(player.getUUID());
            if (viewerSeq == null || viewerSeq != displaySeq) {
                hasUnsyncedViewer = true;
                break;
            }
        }

        if (!cpu.isFbDirty() && !hasUnsyncedViewer) {
            return;
        }

        VirtualCpu.DisplaySnapshot snapshot = cpu.consumeDisplayDelta(hasUnsyncedViewer);
        if (snapshot == null) {
            if (hasUnsyncedViewer) {
                if (displaySeq == 0L) {
                    displaySeq = 1L;
                }
                List<SyncFramebufferPacket> fullPackets = snapshotFullFrame(pos, displaySeq);
                for (ServerPlayer player : viewers) {
                    Long viewerSeq = syncedViewers.get(player.getUUID());
                    if (viewerSeq == null || viewerSeq != displaySeq) {
                        for (SyncFramebufferPacket pkt : fullPackets) {
                            PacketDistributor.sendToPlayer(player, pkt);
                        }
                        syncedViewers.put(player.getUUID(), displaySeq);
                    }
                }
            }
            return;
        }

        long prevSeq = displaySeq;
        long nextSeq = ++displaySeq;

        byte[] deltaBytes = null;
        if (!snapshot.fullFrame()) {
            byte[] encoded = FramebufferCodec.compressDelta(snapshot.scroll(), snapshot.dirtyRects(), snapshot.dirtyRectPixels());
            if (encoded.length > 0 && encoded.length <= FramebufferCodec.PACKET_BYTES) {
                deltaBytes = encoded;
            }
        }

        List<SyncFramebufferPacket> fullPackets = null;
        if (hasUnsyncedViewer || deltaBytes == null) {
            int[] fullPixels = snapshot.fullPixels();
            if (fullPixels == null && snapshot.mode() == 1) {
                synchronized (cpu.getExecutionLock()) {
                    fullPixels = cpu.snapshotActiveFramebufferForSave();
                }
            }
            fullPackets = SyncFramebufferPacket.fullFrame(
                    pos,
                    snapshot.mode(),
                    nextSeq,
                    fullPixels != null ? fullPixels : new int[0]
            );
        }

        SyncFramebufferPacket deltaPacket = deltaBytes != null
                ? SyncFramebufferPacket.delta(pos, snapshot.mode(), prevSeq, nextSeq, deltaBytes)
                : null;

        for (ServerPlayer player : viewers) {
            Long viewerSeq = syncedViewers.get(player.getUUID());
            if (deltaPacket != null && viewerSeq != null && viewerSeq == prevSeq) {
                PacketDistributor.sendToPlayer(player, deltaPacket);
            } else {
                for (SyncFramebufferPacket pkt : fullPackets) {
                    PacketDistributor.sendToPlayer(player, pkt);
                }
            }
            syncedViewers.put(player.getUUID(), nextSeq);
        }
    }

    private void syncDisplayForJoiningViewer(ServerLevel serverLevel, BlockPos pos, ServerPlayer joiningPlayer) {
        boolean hasOtherViewers = false;
        for (ServerPlayer viewer : findDisplayViewers(serverLevel)) {
            if (!viewer.getUUID().equals(joiningPlayer.getUUID())) {
                hasOtherViewers = true;
                break;
            }
        }
        if (hasOtherViewers) {
            syncDisplayToViewers(serverLevel, pos);
        }
        List<SyncFramebufferPacket> packets;
        synchronized (cpu.getExecutionLock()) {
            if (!hasOtherViewers) {
                cpu.clearPendingDisplayDelta();
            }
            if (displaySeq == 0L) {
                displaySeq = 1L;
            }
            packets = snapshotFullFrame(pos, displaySeq);
        }
        for (SyncFramebufferPacket strip : packets) {
            PacketDistributor.sendToPlayer(joiningPlayer, strip);
        }
        syncedViewers.put(joiningPlayer.getUUID(), displaySeq);
    }

    public void handleFramebufferResyncRequest(ServerPlayer serverPlayer) {
        if (level instanceof ServerLevel serverLevel && !isRemoved()) {
            syncedViewers.remove(serverPlayer.getUUID());
            syncDisplayToViewers(serverLevel, worldPosition);
        }
    }

    private List<SyncFramebufferPacket> snapshotFullFrame(BlockPos pos, long seq) {
        int mode;
        int[] pixels;
        synchronized (cpu.getExecutionLock()) {
            mode = cpu.getDisplayMode();
            pixels = mode == 1 ? cpu.snapshotActiveFramebufferForSave() : new int[0];
        }
        return SyncFramebufferPacket.fullFrame(pos, mode, seq, pixels);
    }

    public void broadcastSpeakerAudio(ServerLevel level, BlockPos speakerPos, byte[] audioSamples) {
        Vec3 source = SubLevelCoordinates.worldPosition(level, Vec3.atCenterOf(speakerPos));
        double maxDistSq = 32.0 * 32.0;
        PlayAudioPacket packet = new PlayAudioPacket(worldPosition, speakerPos, audioSamples, 8000, true);
        for (ServerPlayer player : level.players()) {
            if (SubLevelCoordinates.worldPosition(level, player.position()).distanceToSqr(source) <= maxDistSq
                    || player.containerMenu instanceof ComputerMenu menu && menu.getBlockEntity() == this) {
                sendAudio(player, packet);
            }
        }
    }

    private void sendAudio(ServerPlayer player, PlayAudioPacket packet) {
        PacketDistributor.sendToPlayer(player, packet);
        audioListeners.add(player.getUUID());
    }

    private void saveCpuStateToNbt(CompoundTag cpuTag) {
        cpuTag.putInt("State", cpu.getState().ordinal());
        cpuTag.putInt("Pc", cpu.getPc());
        cpuTag.putInt("RegA", cpu.getRegA());
        cpuTag.putInt("RegB", cpu.getRegB());
        cpuTag.putInt("RegC", cpu.getRegC());
        cpuTag.putInt("RegD", cpu.getRegD());
        cpuTag.putBoolean("FlagZ", cpu.isFlagZ());
        cpuTag.putBoolean("FlagS", cpu.isFlagS());
        cpuTag.putInt("Cycles", cpu.getCycles());
        cpuTag.putString("ErrorMessage", cpu.getErrorMessage() != null ? cpu.getErrorMessage() : "");
        cpuTag.putBoolean("InterruptsEnabled", cpu.isInterruptsEnabled());
        cpuTag.putBoolean("InInterruptHandler", cpu.isInInterruptHandler());
        cpuTag.putInt("TimerHz", cpu.getTimerHz());
        cpuTag.putInt("SleepTicksRemaining", cpu.getSleepTicksRemaining());

        ListTag callStackTag = new ListTag();
        for (int v : cpu.getCallStack()) {
            CompoundTag elem = new CompoundTag();
            elem.putInt("V", v);
            callStackTag.add(elem);
        }
        cpuTag.put("CallStack", callStackTag);

        ListTag dataStackTag = new ListTag();
        for (int v : cpu.getDataStack()) {
            CompoundTag elem = new CompoundTag();
            elem.putInt("V", v);
            dataStackTag.add(elem);
        }
        cpuTag.put("DataStack", dataStackTag);

        ListTag intStackTag = new ListTag();
        for (VirtualCpu.CpuContext ctx : cpu.getInterruptStack()) {
            CompoundTag ctxTag = new CompoundTag();
            ctxTag.putInt("Pc", ctx.pc());
            ctxTag.putInt("RegA", ctx.regA());
            ctxTag.putInt("RegB", ctx.regB());
            ctxTag.putInt("RegC", ctx.regC());
            ctxTag.putInt("RegD", ctx.regD());
            ctxTag.putBoolean("FlagZ", ctx.flagZ());
            ctxTag.putBoolean("FlagS", ctx.flagS());
            ctxTag.putBoolean("RestoreRegs", ctx.restoreRegs());
            intStackTag.add(ctxTag);
        }
        cpuTag.put("InterruptStack", intStackTag);

        CompoundTag ivtTag = new CompoundTag();
        for (Map.Entry<Integer, Integer> entry : cpu.getIvt().entrySet()) {
            ivtTag.putInt(String.valueOf(entry.getKey()), entry.getValue());
        }
        cpuTag.put("IVT", ivtTag);

        byte[] binary = cpu.getBinaryImage();
        if (binary != null && binary.length > 0) {
            cpuTag.putByteArray("ProgramBinary", binary);
        }

        byte[] biosRomfs = cpu.getBiosRomfs();
        if (biosRomfs != null && biosRomfs.length > 0) {
            cpuTag.putByteArray("BiosRomfs", biosRomfs);
        }
        byte[] activeRomfs = cpu.getActiveRomfs();
        if (activeRomfs != null && activeRomfs.length > 0) {
            cpuTag.putByteArray("ActiveRomfs", activeRomfs);
        }

        byte[] compressedRam = cpu.getCompressedRam();
        if (compressedRam != null && compressedRam.length > 0) {
            cpuTag.putByteArray("Ram", compressedRam);
        }
    }

    private void loadCpuStateFromNbt(CompoundTag cpuTag) {
        if (cpuTag.contains("BiosRomfs", Tag.TAG_BYTE_ARRAY)) {
            cpu.setBiosRomfs(cpuTag.getByteArray("BiosRomfs"));
        } else if (socData != null) {
            cpu.setBiosRomfs(socData.romfs());
        }
        if (cpuTag.contains("ActiveRomfs", Tag.TAG_BYTE_ARRAY)) {
            cpu.setActiveRomfs(cpuTag.getByteArray("ActiveRomfs"));
        } else {
            cpu.setActiveRomfs(cpu.getBiosRomfs());
        }

        if (cpuTag.contains("ProgramBinary", Tag.TAG_BYTE_ARRAY)) {
            cpu.loadBinaryImage(cpuTag.getByteArray("ProgramBinary"));
        }

        if (cpuTag.contains("Ram", Tag.TAG_BYTE_ARRAY)) {
            cpu.loadCompressedRam(cpuTag.getByteArray("Ram"));
        }

        if (cpuTag.contains("Pc")) cpu.setPc(cpuTag.getInt("Pc"));
        if (cpuTag.contains("RegA")) cpu.setRegA(cpuTag.getInt("RegA"));
        if (cpuTag.contains("RegB")) cpu.setRegB(cpuTag.getInt("RegB"));
        if (cpuTag.contains("RegC")) cpu.setRegC(cpuTag.getInt("RegC"));
        if (cpuTag.contains("RegD")) cpu.setRegD(cpuTag.getInt("RegD"));
        if (cpuTag.contains("FlagZ")) cpu.setFlagZ(cpuTag.getBoolean("FlagZ"));
        if (cpuTag.contains("FlagS")) cpu.setFlagS(cpuTag.getBoolean("FlagS"));
        if (cpuTag.contains("Cycles")) cpu.setCycles(cpuTag.getInt("Cycles"));
        if (cpuTag.contains("ErrorMessage")) cpu.setErrorMessage(cpuTag.getString("ErrorMessage"));
        if (cpuTag.contains("InterruptsEnabled")) cpu.setInterruptsEnabled(cpuTag.getBoolean("InterruptsEnabled"));
        if (cpuTag.contains("InInterruptHandler")) cpu.setInInterruptHandler(cpuTag.getBoolean("InInterruptHandler"));
        if (cpuTag.contains("TimerHz")) cpu.setTimerHz(cpuTag.getInt("TimerHz"));
        if (cpuTag.contains("SleepTicksRemaining")) cpu.setSleepTicksRemaining(cpuTag.getInt("SleepTicksRemaining"));

        if (cpuTag.contains("CallStack")) {
            List<Integer> list = new ArrayList<>();
            ListTag callTag = cpuTag.getList("CallStack", Tag.TAG_COMPOUND);
            for (int i = 0; i < callTag.size(); i++) {
                list.add(callTag.getCompound(i).getInt("V"));
            }
            cpu.setCallStack(list);
        }

        if (cpuTag.contains("DataStack")) {
            List<Integer> list = new ArrayList<>();
            ListTag dataTag = cpuTag.getList("DataStack", Tag.TAG_COMPOUND);
            for (int i = 0; i < dataTag.size(); i++) {
                list.add(dataTag.getCompound(i).getInt("V"));
            }
            cpu.setDataStack(list);
        }

        if (cpuTag.contains("InterruptStack")) {
            List<VirtualCpu.CpuContext> list = new ArrayList<>();
            ListTag intTag = cpuTag.getList("InterruptStack", Tag.TAG_COMPOUND);
            for (int i = 0; i < intTag.size(); i++) {
                CompoundTag c = intTag.getCompound(i);
                list.add(new VirtualCpu.CpuContext(
                        c.getInt("Pc"),
                        c.getInt("RegA"),
                        c.getInt("RegB"),
                        c.getInt("RegC"),
                        c.getInt("RegD"),
                        c.getBoolean("FlagZ"),
                        c.getBoolean("FlagS"),
                        c.getBoolean("RestoreRegs")
                ));
            }
            cpu.setInterruptStack(list);
        }

        if (cpuTag.contains("IVT")) {
            CompoundTag ivtTag = cpuTag.getCompound("IVT");
            Map<Integer, Integer> map = new HashMap<>();
            for (String key : ivtTag.getAllKeys()) {
                try {
                    map.put(Integer.parseInt(key), ivtTag.getInt(key));
                } catch (NumberFormatException ignored) {}
            }
            cpu.setIvt(map);
        }

        if (cpuTag.contains("State")) {
            int stateOrd = cpuTag.getInt("State");
            VirtualCpu.State[] states = VirtualCpu.State.values();
            if (stateOrd >= 0 && stateOrd < states.length) {
                cpu.setState(states[stateOrd]);
            }
        }
    }

    private static final int MAX_UPDATE_TERMINAL_LINES = 60;
    private static final int MAX_UPDATE_TERMINAL_CHARS = 32_768;
    private static final int MAX_UPDATE_ERROR_CHARS = 1024;

    private static byte[] readSocBiosFromNbt(CompoundTag socTag) {
        if (socTag.contains("BiosBinary", Tag.TAG_BYTE_ARRAY)) {
            return socTag.getByteArray("BiosBinary");
        }
        return new byte[0];
    }

    private static CompoundTag serializeSocTag(SocData data) {
        return serializeSocTag(data, true);
    }

    static CompoundTag serializeSocTag(SocData data, boolean includeBios) {
        CompoundTag socTag = new CompoundTag();
        ListTag instTag = new ListTag();
        for (String s : data.storedInstructions()) instTag.add(StringTag.valueOf(s));
        socTag.put("Instructions", instTag);
        socTag.putInt("RamCapacity", data.ramCapacity());
        if (includeBios && data.bios().length > 0) {
            socTag.putByteArray("BiosBinary", data.bios());
        }
        if (includeBios && data.romfs().length > 0) {
            socTag.putByteArray("RomfsBinary", data.romfs());
        }
        socTag.putBoolean("HasNvme", data.hasNvme());
        socTag.putInt("StorageCapacity", data.storageCapacity());
        return socTag;
    }

    static SocData deserializeSocTag(CompoundTag socTag) {
        List<String> instructions = new ArrayList<>();
        ListTag instTag = socTag.getList("Instructions", Tag.TAG_STRING);
        for (int i = 0; i < instTag.size(); i++) instructions.add(instTag.getString(i));

        int ramCap = socTag.getInt("RamCapacity");
        byte[] bios = readSocBiosFromNbt(socTag);
        byte[] romfs = socTag.contains("RomfsBinary", Tag.TAG_BYTE_ARRAY) ? socTag.getByteArray("RomfsBinary") : new byte[0];
        boolean hasNvme = socTag.getBoolean("HasNvme");
        int storageCap = socTag.getInt("StorageCapacity");
        return new SocData(instructions, ramCap, bios, hasNvme, storageCap, romfs);
    }

    static CompoundTag serializeLightInventory(ItemStackHandler handler, HolderLookup.Provider registries) {
        ItemStackHandler light = new ItemStackHandler(handler.getSlots());
        for (int i = 0; i < handler.getSlots(); i++) {
            ItemStack stack = handler.getStackInSlot(i);
            if (!stack.isEmpty()) {
                ItemStack copy = stack.copy();
                copy.remove(ModDataComponents.ROM_DATA.get());
                copy.remove(ModDataComponents.SOC_DATA.get());
                copy.remove(net.minecraft.core.component.DataComponents.CUSTOM_DATA);
                light.setStackInSlot(i, copy);
            }
        }
        return light.serializeNBT(registries);
    }

    static ListTag serializeBoundedTerminalOutput(List<String> output) {
        List<String> tail = new ArrayList<>();
        int totalChars = 0;
        if (output != null && !output.isEmpty()) {
            for (int i = output.size() - 1; i >= 0 && tail.size() < MAX_UPDATE_TERMINAL_LINES; i--) {
                String line = output.get(i);
                if (line == null) line = "";
                if (line.length() > MAX_UPDATE_TERMINAL_CHARS) {
                    line = line.substring(0, MAX_UPDATE_TERMINAL_CHARS);
                }
                if (totalChars + line.length() > MAX_UPDATE_TERMINAL_CHARS && !tail.isEmpty()) {
                    break;
                }
                tail.add(line);
                totalChars += line.length();
            }
        }
        ListTag terminalTag = new ListTag();
        for (int i = tail.size() - 1; i >= 0; i--) {
            terminalTag.add(StringTag.valueOf(tail.get(i)));
        }
        return terminalTag;
    }

    static String boundString(@Nullable String value, int maxChars) {
        if (value == null) return "";
        return value.length() <= maxChars ? value : value.substring(0, maxChars);
    }

    static CompoundTag buildUpdateTag(
            CompoundTag lightInventory,
            int displayMode,
            int cpuStateOrdinal,
            @Nullable String errorMessage,
            @Nullable SocData socData,
            List<String> terminalOutput
    ) {
        CompoundTag tag = new CompoundTag();
        tag.put("Inventory", lightInventory);
        tag.putInt("DisplayMode", displayMode);
        tag.putInt("CpuState", cpuStateOrdinal);
        tag.putString("ErrorMessage", boundString(errorMessage, MAX_UPDATE_ERROR_CHARS));

        if (socData != null && !socData.instructions().isEmpty()) {
            tag.put("SocData", serializeSocTag(socData, false));
        }

        tag.put("TerminalOutput", serializeBoundedTerminalOutput(terminalOutput));
        return tag;
    }

    @Override
    protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.saveAdditional(tag, registries);
        synchronized (cpu.getExecutionLock()) {
            tag.put("Inventory", itemHandler.serializeNBT(registries));
            tag.putInt("DisplayMode", cpu.getDisplayMode());

            byte[] compressedFb = FramebufferCodec.compress(cpu.getFramebuffer());
            if (compressedFb != null && compressedFb.length > 0) {
                tag.putByteArray("FramebufferCompressed", compressedFb);
            }

            if (socData != null && !socData.instructions().isEmpty()) {
                tag.put("SocData", serializeSocTag(socData));
            }

            ListTag terminalTag = new ListTag();
            for (String line : cpu.getTerminalOutput()) {
                terminalTag.add(StringTag.valueOf(line));
            }
            tag.put("TerminalOutput", terminalTag);
            tag.putInt("CpuState", cpu.getState().ordinal());
            if (onboardDriveId != null) tag.putUUID("OnboardDriveId", onboardDriveId);
            if (onboardStorage.length > 0) {
                tag.putByteArray("OnboardStorage", onboardStorage);
            }

            CompoundTag cpuTag = new CompoundTag();
            saveCpuStateToNbt(cpuTag);
            tag.put("CpuData", cpuTag);
        }
    }

    private void loadInventory(CompoundTag inventory, HolderLookup.Provider registries) {
        CompoundTag upgraded = inventory.copy();
        upgraded.putInt("Size", HARDWARE_SLOTS);
        itemHandler.deserializeNBT(registries, upgraded);
    }

    @Override
    protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.loadAdditional(tag, registries);
        synchronized (cpu.getExecutionLock()) {
            if (tag.contains("Inventory")) {
                loadInventory(tag.getCompound("Inventory"), registries);
            }

            onboardDriveId = tag.hasUUID("OnboardDriveId") ? tag.getUUID("OnboardDriveId") : null;
            onboardStorage = new byte[0];
            if (tag.contains("OnboardStorage", Tag.TAG_BYTE_ARRAY)) {
                onboardStorage = tag.getByteArray("OnboardStorage");
            } else if (tag.contains("BinaryStorage", Tag.TAG_BYTE_ARRAY)) {
                onboardStorage = tag.getByteArray("BinaryStorage");
            }

            if (tag.contains("SocData")) {
                this.socData = deserializeSocTag(tag.getCompound("SocData"));
                this.cpu.setSupportedInstructions(this.socData.instructions());
                this.cpu.setBiosRomfs(this.socData.romfs());
                this.cpu.setActiveRomfs(this.socData.romfs());
            } else {
                this.socData = SocData.EMPTY;
                this.cpu.setSupportedInstructions(Collections.emptyList());
                this.cpu.setBiosRomfs(new byte[0]);
                this.cpu.setActiveRomfs(new byte[0]);
            }

            recalculateHardwareCapabilities();

            if (tag.contains("CpuData")) {
                loadCpuStateFromNbt(tag.getCompound("CpuData"));
            } else {
                if (tag.contains("CpuState")) {
                    int stateOrd = tag.getInt("CpuState");
                    VirtualCpu.State[] states = VirtualCpu.State.values();
                    if (stateOrd >= 0 && stateOrd < states.length) {
                        cpu.setState(states[stateOrd]);
                    }
                }
                if (socData != null && !socData.instructions().isEmpty() && !cpu.hasProgram()) {
                    cpu.loadBinaryImage(socData.bios());
                }
            }

            if (tag.contains("TerminalOutput")) {
                List<String> lines = new ArrayList<>();
                ListTag terminalTag = tag.getList("TerminalOutput", Tag.TAG_STRING);
                for (int i = 0; i < terminalTag.size(); i++) {
                    lines.add(terminalTag.getString(i));
                }
                cpu.setTerminalOutput(lines);
                lastSyncedOutput = new ArrayList<>(lines);
            }

            if (tag.contains("DisplayMode")) {
                cpu.setDisplayMode(tag.getInt("DisplayMode"));
            }
            if (tag.contains("FramebufferCompressed", Tag.TAG_BYTE_ARRAY)) {
                int[] fb = FramebufferCodec.decompress(tag.getByteArray("FramebufferCompressed"));
                FramebufferCodec.restore(fb, cpu.getFramebuffer());
                cpu.setFbDirty(true);
            } else if (tag.contains("Framebuffer", Tag.TAG_INT_ARRAY)) {
                FramebufferCodec.restore(tag.getIntArray("Framebuffer"), cpu.getFramebuffer());
                cpu.setFbDirty(true);
            }

            if (level instanceof ServerLevel) {
                cpu.getNetworkPort().setPolicy(NetworkConfig.policy());
                if (cpu.getState() == VirtualCpu.State.RUNNING) {
                    ComputerThreadManager.register(this);
                    ActiveComputerSyncRegistry.register(this);
                } else {
                    ComputerThreadManager.unregister(this);
                }
            }
        }
    }

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
        return buildUpdateTag(
                serializeLightInventory(itemHandler, registries),
                cpu.getDisplayMode(),
                cpu.getState().ordinal(),
                cpu.getErrorMessage(),
                socData,
                cpu.getTerminalOutput()
        );
    }

    @Nullable
    @Override
    public Packet<ClientGamePacketListener> getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }

    @Override
    public void onDataPacket(net.minecraft.network.Connection net, ClientboundBlockEntityDataPacket pkt, HolderLookup.Provider lookupProvider) {
        CompoundTag tag = pkt.getTag();
        if (tag != null) {
            handleUpdateTag(tag, lookupProvider);
        }
    }

    @Override
    public void handleUpdateTag(CompoundTag tag, HolderLookup.Provider lookupProvider) {
        if (tag.contains("Inventory")) {
            loadInventory(tag.getCompound("Inventory"), lookupProvider);
        }
        if (tag.contains("SocData")) {
            this.socData = deserializeSocTag(tag.getCompound("SocData"));
        } else {
            this.socData = SocData.EMPTY;
        }
        recalculateHardwareCapabilities();

        if (tag.contains("TerminalOutput")) {
            List<String> lines = new ArrayList<>();
            ListTag terminalTag = tag.getList("TerminalOutput", Tag.TAG_STRING);
            for (int i = 0; i < terminalTag.size(); i++) {
                lines.add(terminalTag.getString(i));
            }
            cpu.setTerminalOutput(lines);
            lastSyncedOutput = new ArrayList<>(lines);
        }
        if (tag.contains("DisplayMode")) {
            cpu.setDisplayMode(tag.getInt("DisplayMode"));
        }
        if (tag.contains("CpuState")) {
            int stateOrd = tag.getInt("CpuState");
            VirtualCpu.State[] states = VirtualCpu.State.values();
            if (stateOrd >= 0 && stateOrd < states.length) {
                cpu.setState(states[stateOrd]);
            }
        }
        if (tag.contains("ErrorMessage")) {
            cpu.setErrorMessage(tag.getString("ErrorMessage"));
        }
    }

    @Override
    public Component getDisplayName() {
        return Component.translatable("block.siliconcraft.computer");
    }

    @Override
    public AbstractContainerMenu createMenu(int containerId, Inventory playerInventory, Player player) {
        if (player instanceof ServerPlayer serverPlayer) {
            syncDisplayForJoiningViewer(serverPlayer.serverLevel(), worldPosition, serverPlayer);
        }
        return new ComputerMenu(containerId, playerInventory, this, this.dataAccess);
    }
}
