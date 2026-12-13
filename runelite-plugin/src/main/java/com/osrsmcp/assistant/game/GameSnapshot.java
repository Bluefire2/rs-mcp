package com.osrsmcp.assistant.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import net.runelite.api.Client;
import net.runelite.api.EquipmentInventorySlot;
import net.runelite.api.GameState;
import net.runelite.api.Item;
import net.runelite.api.ItemComposition;
import net.runelite.api.ItemContainer;
import net.runelite.api.Player;
import net.runelite.api.Skill;
import net.runelite.api.WorldType;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.gameval.InventoryID;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.game.ItemManager;

/**
 * Reads the running game client for the server's ask harness: who is playing ({@link #player()})
 * and a snapshot of their state ({@link #live()}), in the shapes POST /api/ask takes. Everything
 * is read on the client thread.
 */
public class GameSnapshot
{
	private static final long CLIENT_THREAD_TIMEOUT_SECONDS = 5;

	private final Client client;
	private final ClientThread clientThread;
	private final ItemManager itemManager;

	public GameSnapshot(Client client, ClientThread clientThread, ItemManager itemManager)
	{
		this.client = client;
		this.clientThread = clientThread;
		this.itemManager = itemManager;
	}

	/** {@code {"name", "account_type"}} for the logged-in character, or null when logged out. */
	public JsonObject player()
	{
		return onClientThread(() -> {
			Player player = client.getLocalPlayer();
			if (client.getGameState() != GameState.LOGGED_IN || player == null || player.getName() == null)
			{
				return null;
			}
			JsonObject out = new JsonObject();
			out.addProperty("name", player.getName());
			out.addProperty("account_type", hiscoreAccountType());
			return out;
		});
	}

	/**
	 * {@code {"player", "inventory", "equipment", "bank"}} as the client has them now, or null when
	 * logged out. {@code bank} is left out until the bank has been opened since login.
	 */
	public JsonObject live()
	{
		return onClientThread(() -> {
			Player player = client.getLocalPlayer();
			if (client.getGameState() != GameState.LOGGED_IN || player == null)
			{
				return null;
			}
			JsonObject out = new JsonObject();
			out.add("player", playerState(player));
			out.add("inventory", inventory());
			out.add("equipment", equipment());
			JsonArray bank = bank();
			if (bank != null)
			{
				out.add("bank", bank);
			}
			return out;
		});
	}

	private JsonObject playerState(Player player)
	{
		JsonObject out = new JsonObject();
		out.addProperty("source", "RuneLite client (live)");
		out.addProperty("read_at", Instant.now().toString());
		out.addProperty("name", player.getName());
		out.addProperty("account_type", accountTypeDescription());
		out.addProperty("hiscores_account_type", hiscoreAccountType());
		out.addProperty("world", client.getWorld());
		JsonArray worldTypes = new JsonArray();
		for (WorldType type : client.getWorldType())
		{
			worldTypes.add(type.name().toLowerCase(Locale.ROOT));
		}
		out.add("world_types", worldTypes);
		WorldPoint location = player.getWorldLocation();
		if (location != null)
		{
			JsonObject loc = new JsonObject();
			loc.addProperty("x", location.getX());
			loc.addProperty("y", location.getY());
			loc.addProperty("plane", location.getPlane());
			loc.addProperty("region_id", location.getRegionID());
			loc.addProperty("in_instance", client.getTopLevelWorldView().isInstance());
			out.add("location", loc);
		}
		out.addProperty("combat_level", player.getCombatLevel());
		out.addProperty("run_energy_percent", client.getEnergy() / 100);
		out.addProperty("special_attack_percent", client.getVarpValue(VarPlayerID.SA_ENERGY) / 10);
		out.addProperty("weight_kg", client.getWeight());
		JsonObject skills = new JsonObject();
		long totalXp = 0;
		int totalLevel = 0;
		for (Skill skill : Skill.values())
		{
			JsonObject s = new JsonObject();
			int real = client.getRealSkillLevel(skill);
			int xp = client.getSkillExperience(skill);
			s.addProperty("level", real);
			s.addProperty("current", client.getBoostedSkillLevel(skill));
			s.addProperty("xp", xp);
			skills.add(skill.getName().toLowerCase(Locale.ROOT), s);
			totalLevel += real;
			totalXp += xp;
		}
		out.add("skills", skills);
		out.addProperty("total_level", totalLevel);
		out.addProperty("total_xp", totalXp);
		return out;
	}

	private JsonArray inventory()
	{
		JsonArray out = new JsonArray();
		ItemContainer inv = client.getItemContainer(InventoryID.INV);
		if (inv == null)
		{
			return out;
		}
		Item[] items = inv.getItems();
		for (int slot = 0; slot < items.length; slot++)
		{
			Item item = items[slot];
			if (item.getId() < 0 || item.getQuantity() <= 0)
			{
				continue;
			}
			JsonObject entry = describe(item);
			entry.addProperty("slot", slot);
			out.add(entry);
		}
		return out;
	}

	private JsonArray equipment()
	{
		JsonArray out = new JsonArray();
		ItemContainer worn = client.getItemContainer(InventoryID.WORN);
		if (worn == null)
		{
			return out;
		}
		for (EquipmentInventorySlot slot : EquipmentInventorySlot.values())
		{
			Item item = worn.getItem(slot.getSlotIdx());
			if (item == null || item.getId() < 0 || item.getQuantity() <= 0)
			{
				continue;
			}
			JsonObject entry = describe(item);
			entry.addProperty("slot", slot.name().toLowerCase(Locale.ROOT));
			out.add(entry);
		}
		return out;
	}

	/** The bank without placeholders, or null when it hasn't been opened since login. */
	private JsonArray bank()
	{
		ItemContainer bank = client.getItemContainer(InventoryID.BANK);
		if (bank == null)
		{
			return null;
		}
		JsonArray out = new JsonArray();
		for (Item item : bank.getItems())
		{
			if (item.getId() < 0 || item.getQuantity() <= 0)
			{
				continue;
			}
			if (itemManager.getItemComposition(item.getId()).getPlaceholderTemplateId() != -1)
			{
				continue;
			}
			out.add(describe(item));
		}
		return out;
	}

	/** Name, quantity and the price of one: {@code ge_price} and {@code high_alch_price}. */
	private JsonObject describe(Item item)
	{
		ItemComposition composition = itemManager.getItemComposition(item.getId());
		int priceId = itemManager.canonicalize(item.getId());
		JsonObject entry = new JsonObject();
		entry.addProperty("name", composition.getName());
		entry.addProperty("id", item.getId());
		entry.addProperty("quantity", item.getQuantity());
		if (composition.getNote() != -1)
		{
			entry.addProperty("noted", true);
		}
		entry.addProperty("ge_price", itemManager.getItemPrice(priceId));
		entry.addProperty("high_alch_price", itemManager.getItemComposition(priceId).getHaPrice());
		return entry;
	}

	/** The hiscores table this account appears on, as the server's account_type names it. */
	private String hiscoreAccountType()
	{
		EnumSet<WorldType> worldTypes = client.getWorldType();
		if (worldTypes.contains(WorldType.SEASONAL))
		{
			return "seasonal";
		}
		if (worldTypes.contains(WorldType.DEADMAN))
		{
			return "deadman";
		}
		switch (client.getVarbitValue(VarbitID.IRONMAN))
		{
			case 1:
				return "ironman";
			case 2:
				return "ultimate";
			case 3:
				return "hardcore_ironman";
			default:
				// Regular and every group ironman variant are on the main hiscores.
				return "regular";
		}
	}

	private String accountTypeDescription()
	{
		switch (client.getVarbitValue(VarbitID.IRONMAN))
		{
			case 1:
				return "ironman";
			case 2:
				return "ultimate ironman";
			case 3:
				return "hardcore ironman";
			case 4:
				return "group ironman";
			case 5:
				return "hardcore group ironman";
			case 6:
				return "unranked group ironman";
			default:
				return "regular (not an ironman)";
		}
	}

	private <T> T onClientThread(Supplier<T> supplier)
	{
		CompletableFuture<T> future = new CompletableFuture<>();
		clientThread.invoke(() -> {
			try
			{
				future.complete(supplier.get());
			}
			catch (Throwable t)
			{
				future.completeExceptionally(t);
			}
		});
		try
		{
			return future.get(CLIENT_THREAD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		}
		catch (Exception e)
		{
			throw new IllegalStateException("Couldn't read the game client: " + e.getMessage(), e);
		}
	}
}
