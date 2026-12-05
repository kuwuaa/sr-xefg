package local.srxefg;

import io.homo.superresolution.api.SuperResolutionAPI;
import io.homo.superresolution.api.event.FrameGenerationRegisterEvent;
import io.homo.superresolution.api.registry.BackendGroup;
import io.homo.superresolution.api.registry.framegeneration.FrameGenerationDescription;
import io.homo.superresolution.api.registry.framegeneration.FrameGenerationExecutionModel;
import io.homo.superresolution.api.registry.framegeneration.FrameGenerationRegistry;
import io.homo.superresolution.api.registry.lowlatency.LowLatencyBinding;
import io.homo.superresolution.api.utils.Requirement;
import local.srxefg.nativebridge.XeFgRuntimeExtractor;
import local.srxefg.provider.XeFgFrameGenerationProvider;
import net.minecraft.network.chat.Component;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Mod(SrXeFgMod.MOD_ID)
public final class SrXeFgMod {
    public static final String MOD_ID = "sr_xefg";
    public static final String GROUP_ID = "sr_xefg:xefg";
    public static final String PROVIDER_ID = "sr_xefg:xefg_tensor";

    private static final Logger LOGGER = LoggerFactory.getLogger("SR-XeFG");
    private static final BackendGroup XEFG_GROUP = BackendGroup.of(
            GROUP_ID,
            Component.translatable("sr_xefg.group.xefg")
    );

    public SrXeFgMod() {
        if (FMLEnvironment.dist != Dist.CLIENT) {
            return;
        }
        SuperResolutionAPI.EVENT_BUS.addListener(FrameGenerationRegisterEvent.class, this::onFrameGenerationRegister);
        IEventBus modBus = FMLJavaModLoadingContext.get().getModEventBus();
        modBus.addListener(this::onClientSetup);
        LOGGER.info("SR-XeFG subscribed to SuperResolution FrameGenerationRegisterEvent");
    }

    private void onFrameGenerationRegister(FrameGenerationRegisterEvent event) {
        registerProvidersIfNeeded();
    }

    private void onClientSetup(FMLClientSetupEvent event) {
        registerProvidersIfNeeded();
    }

    public static synchronized void registerProvidersIfNeeded() {
        if (!FrameGenerationRegistry.isRegistered(GROUP_ID)) {
            FrameGenerationRegistry.register(
                    FrameGenerationDescription.builder()
                            .id(GROUP_ID)
                            .displayName(XEFG_GROUP.getDisplayName())
                            .automatic()
                            .group(XEFG_GROUP)
                            .build()
            );
        }

        if (!FrameGenerationRegistry.isRegistered(PROVIDER_ID)) {
            Requirement requirement = Requirement.nothing()
                    .requireVulkan(true)
                    .requireVulkanDeviceExtension("VK_KHR_external_memory_win32")
                    .requireVulkanDeviceExtension("VK_KHR_external_semaphore_win32")
                    .requireVulkanDeviceExtension("VK_KHR_timeline_semaphore")
                    .isTrue(XeFgRuntimeExtractor::isWindowsX64);

            FrameGenerationDescription desc = FrameGenerationDescription.builder()
                    .id(PROVIDER_ID)
                    .displayName(Component.translatable("sr_xefg.provider.xefg_tensor"))
                    .group(XEFG_GROUP)
                    .priority(100)
                    .executionModel(FrameGenerationExecutionModel.APPLICATION_MANAGED_ASYNC)
                    .lowLatencyBinding(LowLatencyBinding.none())
                    .requirement(requirement)
                    .providerFactory(XeFgFrameGenerationProvider::new)
                    .build();

            FrameGenerationRegistry.register(desc);
            FrameGenerationRegistry.invalidateSupportCache(PROVIDER_ID);
            LOGGER.info("SR-XeFG registered native provider '{}' (group '{}', APPLICATION_MANAGED_ASYNC)", PROVIDER_ID, GROUP_ID);
        }
    }
}
