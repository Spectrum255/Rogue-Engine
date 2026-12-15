package spectrum255.rogueengine.inventory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.ItemStackWithSlot;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;

public final class PlayerInventorySnapshot {
	private final CompoundTag data;

	public PlayerInventorySnapshot(CompoundTag data) {
		this.data = Objects.requireNonNull(data, "data").copy();
		validate(this.data);
	}

	public static PlayerInventorySnapshot empty() {
		CompoundTag data = new CompoundTag();
		data.put("items", new ListTag());
		data.putInt("selected", 0);
		data.put("equipment", new CompoundTag());
		data.put("enderChest", new ListTag());
		return new PlayerInventorySnapshot(data);
	}

	public static PlayerInventorySnapshot capture(ServerPlayer player) {
		TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, player.registryAccess());
		player.getInventory().save(output.list("items", ItemStackWithSlot.CODEC));
		output.putInt("selected", player.getInventory().getSelectedSlot());
		EntityEquipment equipment = new EntityEquipment();
		for (EquipmentSlot slot : EquipmentSlot.values()) {
			equipment.set(slot, player.getItemBySlot(slot).copy());
		}
		output.store("equipment", EntityEquipment.CODEC, equipment);
		player.getEnderChestInventory().storeAsItemList(output.list("enderChest", ItemStack.CODEC));
		return new PlayerInventorySnapshot(output.buildResult());
	}

	public void apply(ServerPlayer player) {
		ValueInput input = TagValueInput.create(ProblemReporter.DISCARDING, player.registryAccess(), data.copy());
		player.getInventory().load(input.listOrEmpty("items", ItemStackWithSlot.CODEC));
		player.getInventory().setSelectedSlot(Math.clamp(input.getIntOr("selected", 0), 0,
				player.getInventory().getSelectionSize() - 1));
		EntityEquipment equipment = input.read("equipment", EntityEquipment.CODEC).orElseGet(EntityEquipment::new);
		for (EquipmentSlot slot : EquipmentSlot.values()) {
			player.setItemSlot(slot, equipment.get(slot).copy());
		}
		player.getEnderChestInventory().clearContent();
		player.getEnderChestInventory().fromItemList(input.listOrEmpty("enderChest", ItemStack.CODEC));
		player.inventoryMenu.broadcastChanges();
		player.containerMenu.broadcastChanges();
	}

	/**
	 * Adds the box's copy to what the player already carries, instead of replacing it.
	 *
	 * <p>The ender chest is deliberately not part of a merge. A merge is the action that lets two namespaces keep
	 * their own things, and the chest is one personal container: pouring the box's copy into the player's own would
	 * hand them the box's contents a second time in a place no box can reach again. The copy stays on the box's
	 * node for the next visit, which is where {@link #apply} would hand it back wholesale.</p>
	 */
	public void mergeInto(ServerPlayer player, ServerLevel destination, BlockPos position) {
		ValueInput input = TagValueInput.create(ProblemReporter.DISCARDING, player.registryAccess(), data.copy());
		List<ItemStack> overflow = new ArrayList<>(InventoryMerger.merge(player.getInventory(),
				inventoryItems(input), Inventory.INVENTORY_SIZE));
		dropOverflow(destination, position, overflow);
		player.inventoryMenu.broadcastChanges();
		player.containerMenu.broadcastChanges();
	}

	/**
	 * What the box's copy of the inventory contributes to the player's main inventory: every hotbar and stack item,
	 * plus the armour and offhand they were wearing, in that order.
	 *
	 * <p>The held stack is deliberately absent. {@code Inventory.save} writes the whole 36 slot list including the
	 * hotbar, and {@code PlayerEquipment.get(MAINHAND)} aliases {@code getSelectedItem()}, so the item already sits in
	 * {@code items} - appending the equipment entry for it hands the player a second copy.</p>
	 */
	static List<ItemStack> inventoryItems(ValueInput input) {
		List<ItemStack> merged = new ArrayList<>();
		input.listOrEmpty("items", ItemStackWithSlot.CODEC).forEach(slot -> merged.add(slot.stack().copy()));
		EntityEquipment equipment = input.read("equipment", EntityEquipment.CODEC).orElseGet(EntityEquipment::new);
		for (EquipmentSlot slot : EquipmentSlot.values()) {
			if (slot == EquipmentSlot.MAINHAND) {
				continue;
			}
			if (!equipment.get(slot).isEmpty()) {
				merged.add(equipment.get(slot).copy());
			}
		}
		return merged;
	}

	/** The chest half of a stored side: no hotbar alias to skip, so it is taken whole. */
	static List<ItemStack> enderItems(ValueInput input) {
		List<ItemStack> merged = new ArrayList<>();
		input.listOrEmpty("enderChest", ItemStack.CODEC).forEach(stack -> merged.add(stack.copy()));
		return merged;
	}

	private static void dropOverflow(ServerLevel destination, BlockPos position, List<ItemStack> overflow) {
		for (ItemStack stack : overflow) {
			destination.addFreshEntity(new ItemEntity(destination, position.getX() + 0.5, position.getY() + 0.1,
					position.getZ() + 0.5, stack));
		}
	}

	public CompoundTag data() {
		return data.copy();
	}

	/**
	 * Tells recovery code whether a stored side carries anything, so an interrupted transaction can merge
	 * instead of blindly replacing a populated inventory with an empty snapshot.
	 */
	public boolean isEmpty() {
		if (!((ListTag) data.get("items")).isEmpty() || !((ListTag) data.get("enderChest")).isEmpty()) {
			return false;
		}
		CompoundTag equipment = data.getCompoundOrEmpty("equipment");
		for (String key : equipment.keySet()) {
			if (equipment.get(key) instanceof CompoundTag stack && !stack.isEmpty()) {
				return false;
			}
		}
		return true;
	}

	private static void validate(CompoundTag data) {
		if (!(data.get("items") instanceof ListTag) || !(data.get("equipment") instanceof CompoundTag)
				|| !(data.get("enderChest") instanceof ListTag) || !data.contains("selected")) {
			throw new IllegalArgumentException("Invalid player inventory snapshot");
		}
	}

	@Override
	public boolean equals(Object other) {
		return other instanceof PlayerInventorySnapshot snapshot && data.equals(snapshot.data);
	}

	@Override
	public int hashCode() {
		return data.hashCode();
	}
}
