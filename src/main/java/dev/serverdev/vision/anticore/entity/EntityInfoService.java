package dev.serverdev.vision.anticore.entity;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.netty.channel.ChannelHelper;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.enchantment.Enchantment;
import com.github.retrooper.packetevents.protocol.item.enchantment.type.EnchantmentType;
import com.github.retrooper.packetevents.protocol.item.enchantment.type.EnchantmentTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.Equipment;
import com.github.retrooper.packetevents.protocol.player.EquipmentSlot;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.potion.PotionType;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityEquipment;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerRemoveEntityEffect;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnLivingEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnPlayer;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateAttributes;
import dev.serverdev.vision.anticore.packet.PacketGuard;
import dev.serverdev.vision.core.entity.EntityInfoMask;
import dev.serverdev.vision.core.entity.EntityInfoMode;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffect;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Packet-level implementation of player-information hiding and decoys.
 *
 * <p>Real server packets are rewritten on the PacketEvents thread. Synthetic packets are built on
 * the main thread, rewritten through the same methods and sent through {@link #sendObserved} so
 * AntiCheat's outgoing listener still sees exactly what the client receives.</p>
 */
public final class EntityInfoService {
    private static final EquipmentSlot[] CLEARED_SLOTS = {
            EquipmentSlot.MAIN_HAND,
            EquipmentSlot.OFF_HAND,
            EquipmentSlot.BOOTS,
            EquipmentSlot.LEGGINGS,
            EquipmentSlot.CHEST_PLATE,
            EquipmentSlot.HELMET
    };
    private volatile boolean spoofVisible = true;

    public void configure(boolean spoofVisible) {
        this.spoofVisible = spoofVisible;
    }

    public boolean spoofVisible() {
        return spoofVisible;
    }

    /**
     * Rewrites or cancels one outgoing info packet for the given observer/target.
     *
     * @return true when the event was cancelled or its payload changed
     */
    public boolean filter(PacketSendEvent event, EntityInfoMode mode, UUID observerId, int entityId) {
        if (mode == EntityInfoMode.PASS) {
            return false;
        }
        PacketTypeCommon type = event.getPacketType();
        if (mode == EntityInfoMode.HIDDEN) {
            if (isInfoPacket(type)) {
                event.setCancelled(true);
                return true;
            }
            return false;
        }
        if (mode == EntityInfoMode.SPOOF && !spoofVisible) {
            return false;
        }
        if (type == PacketType.Play.Server.ENTITY_METADATA) {
            WrapperPlayServerEntityMetadata wrapper = new WrapperPlayServerEntityMetadata(event);
            wrapper.setEntityMetadata(rewriteMetadata(wrapper.getEntityMetadata(), mode, observerId, entityId));
            event.markForReEncode(true);
            return true;
        }
        if (type == PacketType.Play.Server.SPAWN_PLAYER) {
            WrapperPlayServerSpawnPlayer wrapper = new WrapperPlayServerSpawnPlayer(event);
            wrapper.setEntityMetadata(rewriteMetadata(wrapper.getEntityMetadata(), mode, observerId, entityId));
            event.markForReEncode(true);
            return true;
        }
        if (type == PacketType.Play.Server.SPAWN_LIVING_ENTITY) {
            WrapperPlayServerSpawnLivingEntity wrapper = new WrapperPlayServerSpawnLivingEntity(event);
            wrapper.setEntityMetadata(rewriteMetadata(wrapper.getEntityMetadata(), mode, observerId, entityId));
            event.markForReEncode(true);
            return true;
        }
        if (type == PacketType.Play.Server.ENTITY_EQUIPMENT) {
            if (mode == EntityInfoMode.STRIPPED) {
                event.setCancelled(true);
                return true;
            }
            boolean changed = rewriteEquipment(new WrapperPlayServerEntityEquipment(event), mode, observerId, entityId,
                    clientVersion(event));
            if (changed) {
                event.markForReEncode(true);
            }
            return changed;
        }
        if (type == PacketType.Play.Server.UPDATE_ATTRIBUTES) {
            if (mode == EntityInfoMode.STRIPPED) {
                event.setCancelled(true);
                return true;
            }
            boolean changed = rewriteAttributes(new WrapperPlayServerUpdateAttributes(event), observerId, entityId);
            if (changed) {
                event.markForReEncode(true);
            }
            return changed;
        }
        if (type == PacketType.Play.Server.ENTITY_EFFECT
                || type == PacketType.Play.Server.REMOVE_ENTITY_EFFECT
                || type == PacketType.Play.Server.ENTITY_STATUS
                || type == PacketType.Play.Server.HURT_ANIMATION
                || type == PacketType.Play.Server.DAMAGE_EVENT) {
            if (mode == EntityInfoMode.STRIPPED) {
                event.setCancelled(true);
                return true;
            }
        }
        return false;
    }

    /** Rewrites metadata values for a synthetic packet before it is sent to the client. */
    public void rewriteMetadata(WrapperPlayServerEntityMetadata wrapper, EntityInfoMode mode,
                                UUID observerId, int entityId) {
        wrapper.setEntityMetadata(rewriteMetadata(wrapper.getEntityMetadata(), mode, observerId, entityId));
    }

    /** Rewrites metadata embedded in a legacy player spawn packet. */
    public void rewriteSpawnMetadata(WrapperPlayServerSpawnPlayer wrapper, EntityInfoMode mode,
                                     UUID observerId, int entityId) {
        wrapper.setEntityMetadata(rewriteMetadata(wrapper.getEntityMetadata(), mode, observerId, entityId));
    }

    /** Rewrites metadata embedded in a legacy living-entity spawn packet. */
    public void rewriteSpawnMetadata(WrapperPlayServerSpawnLivingEntity wrapper, EntityInfoMode mode,
                                     UUID observerId, int entityId) {
        wrapper.setEntityMetadata(rewriteMetadata(wrapper.getEntityMetadata(), mode, observerId, entityId));
    }

    /** True when a synthetic equipment packet should carry spoofed values. */
    public boolean rewriteEquipment(WrapperPlayServerEntityEquipment wrapper, EntityInfoMode mode,
                                    UUID observerId, int entityId, ClientVersion version) {
        if (mode != EntityInfoMode.SPOOF || !spoofVisible) {
            return false;
        }
        List<Equipment> equipment = wrapper.getEquipment();
        boolean changed = false;
        for (Equipment entry : equipment) {
            ItemStack item = entry.getItem();
            if (item == null || item.isEmpty()) {
                continue;
            }
            int slot = entry.getSlot().ordinal();
            ItemStack decoy = item.copy();
            decoy.setAmount(EntityInfoMask.decoyCount(observerId, entityId, slot));
            // Durability is server-side state; only the outgoing view is reset. The real item still
            // takes damage and breaks normally, so break events/sounds keep coming from the server.
            if (decoy.hasComponent(com.github.retrooper.packetevents.protocol.component.ComponentTypes.DAMAGE)) {
                decoy.setComponent(com.github.retrooper.packetevents.protocol.component.ComponentTypes.DAMAGE, 0);
            }
            decoy.setEnchantments(decoyEnchantments(observerId, entityId, slot), version);
            boolean glint = item.isEnchanted(version)
                    || item.getComponent(com.github.retrooper.packetevents.protocol.component.ComponentTypes.ENCHANTMENT_GLINT_OVERRIDE)
                    .orElse(Boolean.FALSE);
            decoy.setComponent(com.github.retrooper.packetevents.protocol.component.ComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, glint);
            entry.setItem(decoy);
            changed = true;
        }
        return changed;
    }

    /** Rewrites attributes that reveal player stats without changing rendering-affecting values. */
    public boolean rewriteAttributes(WrapperPlayServerUpdateAttributes wrapper, UUID observerId, int entityId) {
        if (!spoofVisible) {
            return false;
        }
        boolean changed = false;
        for (WrapperPlayServerUpdateAttributes.Property property : wrapper.getProperties()) {
            String key = property.getKey();
            if (key == null && property.getAttribute() != null) {
                key = property.getAttribute().getName().getKey();
            }
            if (!EntityInfoMask.isSpoofedAttribute(key)) {
                continue;
            }
            property.setModifiers(List.of());
            property.setValue(EntityInfoMask.decoyAttribute(key, observerId, entityId));
            changed = true;
        }
        return changed;
    }

    public List<EntityData<?>> rewriteMetadata(List<EntityData<?>> in, EntityInfoMode mode,
                                               UUID observerId, int entityId) {
        if (mode == EntityInfoMode.PASS || (mode == EntityInfoMode.SPOOF && !spoofVisible)) {
            return in;
        }
        List<EntityData<?>> out = new ArrayList<>(in.size() + 4);
        for (EntityData<?> data : in) {
            int index = data.getIndex();
            if (mode == EntityInfoMode.SPOOF) {
                if (index == EntityInfoMask.INDEX_HEALTH && data.getValue() instanceof Float) {
                    out.add(new EntityData<>(index, EntityDataTypes.FLOAT,
                            EntityInfoMask.decoyHealth(observerId, entityId)));
                } else if (index == EntityInfoMask.INDEX_ABSORPTION && data.getValue() instanceof Float) {
                    out.add(new EntityData<>(index, EntityDataTypes.FLOAT,
                            EntityInfoMask.decoyAbsorption(observerId, entityId)));
                } else {
                    out.add(data);
                }
                continue;
            }
            if (EntityInfoMask.isSafeMetadata(index)) {
                out.add(data);
            } else if (index == EntityInfoMask.INDEX_HEALTH) {
                out.add(new EntityData<>(index, EntityDataTypes.FLOAT,
                        EntityInfoMask.decoyHealth(observerId, entityId)));
            } else if (index == EntityInfoMask.INDEX_ABSORPTION) {
                out.add(new EntityData<>(index, EntityDataTypes.FLOAT, 0.0f));
            } else if (index == EntityInfoMask.INDEX_LIVING_FLAGS) {
                out.add(new EntityData<>(index, EntityDataTypes.BYTE, (byte) 0));
            } else if (index == EntityInfoMask.INDEX_ARROWS || index == EntityInfoMask.INDEX_STINGERS
                    || index == EntityInfoMask.INDEX_SCORE) {
                out.add(new EntityData<>(index, EntityDataTypes.INT, 0));
            } else if (index == EntityInfoMask.INDEX_SLEEPING_POS) {
                out.add(new EntityData<>(index, EntityDataTypes.OPTIONAL_BLOCK_POSITION, Optional.empty()));
            }
        }
        return out;
    }

    /** Sends a packet as if the server had sent it, so AntiCheat and other consumers observe it. */
    public void sendObserved(Player observer, PacketWrapper<?> wrapper) {
        User user = PacketEvents.getAPI().getPlayerManager().getUser(observer);
        if (user == null || user.getChannel() == null) {
            return;
        }
        ChannelHelper.runInEventLoop(user.getChannel(), () -> {
            boolean previous = PacketGuard.SELF_SEND.get();
            PacketGuard.SELF_SEND.set(true);
            try {
                user.sendPacket(wrapper);
            } finally {
                PacketGuard.SELF_SEND.set(previous);
            }
        });
    }

    /** Clears every equipment slot the client knows for the entity. */
    public void sendEmptyEquipment(Player observer, int entityId) {
        List<Equipment> empty = new ArrayList<>(CLEARED_SLOTS.length);
        for (EquipmentSlot slot : CLEARED_SLOTS) {
            empty.add(new Equipment(slot, ItemStack.EMPTY));
        }
        sendObserved(observer, new WrapperPlayServerEntityEquipment(entityId, empty));
    }

    /** Removes every potion effect the client may still have for the entity. */
    public void sendRemoveEffects(Player observer, LivingEntity living, int entityId) {
        for (PotionEffect effect : living.getActivePotionEffects()) {
            PotionType type = SpigotConversionUtil.fromBukkitPotionEffectType(effect.getType());
            if (type != null) {
                sendObserved(observer, new WrapperPlayServerRemoveEntityEffect(entityId, type));
            }
        }
    }

    private static boolean isInfoPacket(PacketTypeCommon type) {
        return type == PacketType.Play.Server.ENTITY_METADATA
                || type == PacketType.Play.Server.ENTITY_EQUIPMENT
                || type == PacketType.Play.Server.ENTITY_EFFECT
                || type == PacketType.Play.Server.REMOVE_ENTITY_EFFECT
                || type == PacketType.Play.Server.UPDATE_ATTRIBUTES
                || type == PacketType.Play.Server.ENTITY_STATUS
                || type == PacketType.Play.Server.HURT_ANIMATION
                || type == PacketType.Play.Server.DAMAGE_EVENT;
    }

    private static ClientVersion clientVersion(PacketSendEvent event) {
        User user = event.getUser();
        return user == null ? ClientVersion.getLatest() : user.getClientVersion();
    }

    private static List<Enchantment> decoyEnchantments(UUID observerId, int entityId, int slot) {
        int extra = (int) (EntityInfoMask.unit(observerId, entityId, 64 + slot) * 3.0);
        List<Enchantment> enchantments = new ArrayList<>(1 + extra);
        enchantments.add(new Enchantment(EnchantmentTypes.SHARPNESS,
                1 + (int) (EntityInfoMask.unit(observerId, entityId, 80 + slot) * 5.0)));
        for (int i = 0; i < extra; i++) {
            int pick = 1 + (int) (EntityInfoMask.unit(observerId, entityId, 96 + slot + i) * 5.0);
            enchantments.add(new Enchantment(decoyType(pick),
                    1 + (int) (EntityInfoMask.unit(observerId, entityId, 112 + slot + i) * 3.0)));
        }
        return enchantments;
    }

    /** Resolved lazily so the class can be constructed before PacketEvents finishes loading mappings. */
    private static EnchantmentType decoyType(int pick) {
        return switch (pick) {
            case 1 -> EnchantmentTypes.ALL_DAMAGE_PROTECTION;
            case 2 -> EnchantmentTypes.UNBREAKING;
            case 3 -> EnchantmentTypes.THORNS;
            case 4 -> EnchantmentTypes.BLOCK_EFFICIENCY;
            default -> EnchantmentTypes.MENDING;
        };
    }
}