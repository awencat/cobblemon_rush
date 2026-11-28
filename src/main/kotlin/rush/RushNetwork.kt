package rush

import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry
import net.minecraft.network.RegistryFriendlyByteBuf
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.ComponentSerialization
import net.minecraft.network.codec.ByteBufCodecs
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.resources.ResourceLocation

class RushNetwork : ModInitializer {
    override fun onInitialize() {
        PayloadTypeRegistry.playS2C().register(RushHudPayload.TYPE, RushHudPayload.CODEC)
    }
}

internal data class RushHudPayload(
    val summary: List<Component>,
    val settings: List<Component>,
    val teamA: List<Component>,
    val teamB: List<Component>
) : CustomPacketPayload {
    override fun type(): CustomPacketPayload.Type<RushHudPayload> = TYPE

    companion object {
        const val TEAM_A_COLOR = 0xFF7775
        const val TEAM_B_COLOR = 0x78B4FF
        val TYPE = CustomPacketPayload.Type<RushHudPayload>(ResourceLocation.fromNamespaceAndPath("rush", "hud"))
        private val LINES = ComponentSerialization.STREAM_CODEC.apply(ByteBufCodecs.list())
        val CODEC: StreamCodec<RegistryFriendlyByteBuf, RushHudPayload> = StreamCodec.composite(
            LINES, RushHudPayload::summary,
            LINES, RushHudPayload::settings,
            LINES, RushHudPayload::teamA,
            LINES, RushHudPayload::teamB,
            ::RushHudPayload
        )
        val EMPTY = RushHudPayload(emptyList(), emptyList(), emptyList(), emptyList())
    }
}
