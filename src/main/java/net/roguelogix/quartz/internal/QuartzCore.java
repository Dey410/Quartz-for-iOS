package net.roguelogix.quartz.internal;

import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.objects.ReferenceArraySet;
import it.unimi.dsi.fastutil.objects.ReferenceSet;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.client.event.CustomizeGuiOverlayEvent;
import net.minecraftforge.client.event.ModelEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.roguelogix.phosphophyllite.registry.ClientOnly;
import net.roguelogix.phosphophyllite.registry.OnModLoad;
import net.roguelogix.phosphophyllite.threading.WorkQueue;
import net.roguelogix.phosphophyllite.util.NonnullDefault;
import net.roguelogix.quartz.DrawBatch;
import net.roguelogix.quartz.Quartz;
import net.roguelogix.quartz.QuartzConfig;
import net.roguelogix.quartz.QuartzEvent;
import net.roguelogix.quartz.internal.common.InternalMesh;
import net.roguelogix.quartz.internal.gl33.GL33Core;
import net.roguelogix.quartz.internal.world.WorldEngine;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.joml.Matrix4f;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.lang.ref.Cleaner;
import java.util.List;

@ClientOnly
@NonnullDefault
public abstract class QuartzCore {
    
    public static final Logger LOGGER = LogManager.getLogger("Quartz");
    public static final boolean DEBUG;
    
    @Nonnull
    public static final QuartzCore INSTANCE;
    public static final Cleaner CLEANER = Cleaner.create();
    public static final WorkQueue deletionQueue = new WorkQueue();
    
    public static void mainThreadClean(Object referent, Runnable cleanFunc) {
        CLEANER.register(referent, () -> deletionQueue.enqueueUntracked(cleanFunc));
    }
    
    static {
        if (!Thread.currentThread().getStackTrace()[2].getClassName().equals(EventListener.class.getName())) {
            throw new IllegalStateException("Attempt to init quartz before it is ready");
        }
        LOGGER.info("Quartz Init");
        if (QuartzConfig.INSTANCE.debug) {
            LOGGER.warn("Debug mode enabled, performance may suffer");
        }
        DEBUG = QuartzConfig.INSTANCE.debug;
        final var requestedMode = QuartzConfig.INSTANCE.mode;
        LOGGER.info("Quartz requested backend mode: {}", requestedMode);
        if (requestedMode != QuartzConfig.Mode.OpenGL33) {
            LOGGER.warn("Quartz is locked to OpenGL33; ignoring requested backend mode {}", requestedMode);
        }
        QuartzCore instance = null;
        try {
            instance = tryCreateCore(QuartzConfig.Mode.OpenGL33);
            if (instance == null) {
                throw new IllegalStateException("OpenGL33 QuartzCore failed to load");
            }
            LOGGER.info("Quartz resolved backend: {}", backendName(instance));
        } catch (NoClassDefFoundError e) {
            if (!missingPhosphophyllite(e)) {
                throw e;
            }
            // Phosphophyllite isn't present, print but ignore
            e.printStackTrace();
        }
        // in the event this is null, phos isn't present
        //noinspection ConstantConditions
        INSTANCE = instance;
    }
    
    @Nullable
    private static QuartzCore tryCreateCore(QuartzConfig.Mode mode) {
        try {
            return createCoreUnchecked(mode);
        } catch (NoClassDefFoundError e) {
            if (missingPhosphophyllite(e)) {
                throw e;
            }
            logBackendFailure(mode, e);
            return null;
        } catch (Throwable t) {
            if (t instanceof ThreadDeath threadDeath) {
                throw threadDeath;
            }
            if (t instanceof VirtualMachineError virtualMachineError) {
                throw virtualMachineError;
            }
            logBackendFailure(mode, t);
            return null;
        }
    }
    
    @Nullable
    private static QuartzCore createCoreUnchecked(QuartzConfig.Mode mode) {
        return switch (mode) {
            case OpenGL33 -> GL33Core.INSTANCE;
            default -> null;
        };
    }
    
    private static void logBackendFailure(QuartzConfig.Mode mode, Throwable throwable) {
        LOGGER.error("Quartz backend {} failed to initialize", mode, throwable);
    }
    
    private static boolean missingPhosphophyllite(NoClassDefFoundError error) {
        final var message = error.getMessage();
        return message != null && message.contains("phosphophyllite");
    }
    
    private static String backendName(QuartzCore core) {
        if (core instanceof GL33Core) {
            return "OpenGL33";
        }
        return core.getClass().getSimpleName();
    }
    
    static void init() {
    }
    
    private static boolean wasInit = false;
    
    static void startup() {
        LOGGER.info("Quartz backend selected: {}", backendName(INSTANCE));
        INSTANCE.startupInternal();
        Quartz.EVENT_BUS.post(new QuartzEvent.Startup());
        wasInit = true;
        MinecraftForge.EVENT_BUS.addListener(QuartzCore::addDebugTextEvent);
    }
    
    private static void addDebugTextEvent(CustomizeGuiOverlayEvent.DebugText debugTextEvent) {
        if (!Minecraft.getInstance().options.renderDebug) {
            return;
        }
        final var list = debugTextEvent.getRight();
        list.add("");
        INSTANCE.addDebugText(list);
        list.add("");
    }
    
    private static final ReferenceSet<ResourceLocation> modelsToRegister = new ReferenceArraySet<>();
    
    public static void registerModel(ResourceLocation modelLocation) {
        modelsToRegister.add(modelLocation);
    }
    
    public static void onModelRegisterEvent(ModelEvent.RegisterAdditional event) {
        modelsToRegister.forEach(event::register);
    }
    
    @OnModLoad
    private static void onModLoad() {
        FMLJavaModLoadingContext.get().getModEventBus().addListener(QuartzCore::onModelRegisterEvent);
    }
    
    protected abstract void startupInternal();
    
    public static void shutdown() {
        if (!wasInit) {
            return;
        }
        INSTANCE.entityBatch = null;
        Quartz.EVENT_BUS.post(new QuartzEvent.Shutdown());
        INSTANCE.shutdownInternal();
        // clean everything up, hopefully
        do {
            System.gc();
        } while (deletionQueue.runAll());
        System.gc();
    }
    
    protected abstract void shutdownInternal();
    
    public static void resourcesReloaded() {
        if (!wasInit) {
            return;
        }
        LOGGER.info("Quartz reloading resources for backend: {}", backendName(INSTANCE));
        INSTANCE.meshManager.buildAllMeshes();
        INSTANCE.resourcesReloadedInternal();
    }
    
    protected abstract void resourcesReloadedInternal();
    
    @Nullable
    public DrawBatch entityBatch = null;
    public final WorldEngine worldEngine = new WorldEngine();
    public final InternalMesh.Manager meshManager = new InternalMesh.Manager(allocBuffer(false));
    
    public WorldEngine getWorldEngine() {
        return worldEngine;
    }
    
    public abstract DrawBatch createDrawBatch();
    
    public DrawBatch getEntityBatcher() {
        if (entityBatch == null){
            entityBatch = createDrawBatch();
        }
        return entityBatch;
    }
    
    public abstract Buffer allocBuffer(boolean GPUOnly);
    
    public abstract void frameStart(PoseStack pMatrixStack, float pPartialTicks, long pFinishTimeNano, boolean pDrawBlockOutline, Camera pActiveRenderInfo, GameRenderer pGameRenderer, LightTexture pLightmap, Matrix4f pProjection);
    
    /**
     * This is abstract because VK can handle the writes being done on a separate thread
     */
    public abstract void lightUpdated();
    
    public abstract void preTerrainSetup();
    
    public abstract void shadowPass(PoseStack modelView, Matrix4f projectionMatrix);
    
    public abstract void preOpaque();
    
    public abstract void endOpaque();
    
    public abstract void endTranslucent();
    
    public abstract void waitIdle();
    
    public abstract int frameInFlight();
    
    public abstract void sectionDirty(int x, int y, int z);
    
    public abstract void addDebugText(List<String> list);
}
