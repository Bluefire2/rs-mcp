package com.osrsmcp.assistant.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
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
 * Tools that read the running game client: who and where the player is, levels, inventory, gear
 * and bank. Everything is read on the client thread and is as fresh as the client's own state.
 */
public class GameStateTools
{
	private static final long CLIENT_THREAD_TIMEOUT_SECONDS = 5;
	private static final int DEFAULT_BANK_LIMIT = 100;

	private final Client client;
	private final ClientThread clientThread;
	private final ItemManager itemManager;
	private final ObjectMapper mapper;

	public GameStateTools(Client client, ClientThread clientThread, ItemManager itemManager, ObjectMapper mapper)
	{
		this.client = client;
		this.clientThread = clientThread;
		this.itemManager = itemManager;
		this.mapper = mapper;
	}

	public List<AssistantTool> tools()
	{
		List<AssistantTool> tools = new ArrayList<>();
		tools.add(new LocalTool(
			"get_live_player_state",
			"Read the player's current state straight from their RuneLite client: name, account type, "
				+ "world, tile coordinates and region, combat level, every skill's current (boosted) and real level "
				+ "and XP, run energy, special attack, weight. Live, so fresher than the hiscores. Use it for "
				+ "\"where am I\", current boosts, or exact XP right now.",
			emptySchema(),
			input -> playerState()));
		tools.add(new LocalTool(
			"get_live_inventory_and_equipment",
			"Read the player's inventory and worn equipment straight from their RuneLite client, with item names, "
				+ "quantities and Grand Exchange values. Live and exact.",
			emptySchema(),
			input -> inventoryAndEquipment()));
		tools.add(new LocalTool(
			"get_live_bank",
			"Read the player's bank from their RuneLite client, sorted by total GE value. Only available after the "
				+ "player has opened their bank since logging in; if it hasn't been opened, ask them to open it. "
				+ "Placeholders are left out.",
			bankSchema(),
			this::bank));
		return tools;
	}

	/** The logged-in player's name, or null when not logged in. Safe from any thread. */
	public String playerName()
	{
		return onClientThread(() -> {
			Player player = client.getLocalPlayer();
			return player == null ? null : player.getName();
		});
	}

	/** A line or two about the player for the system prompt, or null when not logged in. */
	public String playerSummary()
	{
		return onClientThread(() -> {
			Player player = client.getLocalPlayer();
			if (client.getGameState() != GameState.LOGGED_IN || player == null || player.getName() == null)
			{
				return null;
			}
			return "The player is logged in as \"" + player.getName() + "\" (account type for the hiscores tools: "
				+ hiscoreAccountType() + "; " + accountTypeDescription() + "), on world " + client.getWorld()
				+ (client.getWorldType().contains(WorldType.MEMBERS) ? " (members)" : " (free-to-play)") + ".";
		});
	}

	private String playerState()
	{
		return onClientThread(() -> {
			Player player = client.getLocalPlayer();
			if (client.getGameState() != GameState.LOGGED_IN || player == null)
			{
				return notLoggedIn();
			}
			ObjectNode out = mapper.createObjectNode();
			out.put("source", "RuneLite client (live)");
			out.put("fetched_at", Instant.now().toString());
			out.put("name", player.getName());
			out.put("account_type", accountTypeDescription());
			out.put("hiscores_account_type", hiscoreAccountType());
			out.put("world", client.getWorld());
			ArrayNode worldTypes = out.putArray("world_types");
			for (WorldType type : client.getWorldType())
			{
				worldTypes.add(type.name().toLowerCase(Locale.ROOT));
			}
			WorldPoint location = player.getWorldLocation();
			if (location != null)
			{
				ObjectNode loc = out.putObject("location");
				loc.put("x", location.getX());
				loc.put("y", location.getY());
				loc.put("plane", location.getPlane());
				loc.put("region_id", location.getRegionID());
				loc.put("in_instance", client.getTopLevelWorldView().isInstance());
			}
			out.put("combat_level", player.getCombatLevel());
			out.put("run_energy_percent", client.getEnergy() / 100);
			out.put("special_attack_percent", client.getVarpValue(VarPlayerID.SA_ENERGY) / 10);
			out.put("weight_kg", client.getWeight());
			ObjectNode skills = out.putObject("skills");
			long totalXp = 0;
			int totalLevel = 0;
			for (Skill skill : Skill.values())
			{
				ObjectNode s = skills.putObject(skill.getName().toLowerCase(Locale.ROOT));
				int real = client.getRealSkillLevel(skill);
				int xp = client.getSkillExperience(skill);
				s.put("level", real);
				s.put("current", client.getBoostedSkillLevel(skill));
				s.put("xp", xp);
				totalLevel += real;
				totalXp += xp;
			}
			out.put("total_level", totalLevel);
			out.put("total_xp", totalXp);
			return write(out);
		});
	}

	private String inventoryAndEquipment()
	{
		return onClientThread(() -> {
			if (client.getGameState() != GameState.LOGGED_IN)
			{
				return notLoggedIn();
			}
			ObjectNode out = mapper.createObjectNode();
			out.put("source", "RuneLite client (live)");
			out.put("fetched_at", Instant.now().toString());

			ObjectNode equipment = out.putObject("equipment");
			ItemContainer worn = client.getItemContainer(InventoryID.WORN);
			long wornValue = 0;
			for (EquipmentInventorySlot slot : EquipmentInventorySlot.values())
			{
				Item item = worn == null ? null : worn.getItem(slot.getSlotIdx());
				if (item == null || item.getId() < 0 || item.getQuantity() <= 0)
				{
					continue;
				}
				ObjectNode entry = describe(item);
				wornValue += entry.path("ge_total").asLong();
				equipment.set(slot.name().toLowerCase(Locale.ROOT), entry);
			}
			out.put("equipment_ge_value", wornValue);

			ArrayNode inventory = out.putArray("inventory");
			ItemContainer inv = client.getItemContainer(InventoryID.INV);
			long invValue = 0;
			int used = 0;
			if (inv != null)
			{
				Item[] items = inv.getItems();
				for (int slot = 0; slot < items.length; slot++)
				{
					Item item = items[slot];
					if (item.getId() < 0 || item.getQuantity() <= 0)
					{
						continue;
					}
					ObjectNode entry = describe(item);
					entry.put("slot", slot);
					invValue += entry.path("ge_total").asLong();
					inventory.add(entry);
					used++;
				}
			}
			out.put("inventory_slots_used", used);
			out.put("inventory_ge_value", invValue);
			return write(out);
		});
	}

	private String bank(JsonNode input)
	{
		String query = input.path("query").asText("").trim().toLowerCase(Locale.ROOT);
		long minValue = input.path("min_value").asLong(0);
		int limit = input.path("limit").asInt(DEFAULT_BANK_LIMIT);
		if (limit <= 0)
		{
			limit = DEFAULT_BANK_LIMIT;
		}
		final int max = limit;
		return onClientThread(() -> {
			if (client.getGameState() != GameState.LOGGED_IN)
			{
				return notLoggedIn();
			}
			ItemContainer bank = client.getItemContainer(InventoryID.BANK);
			if (bank == null)
			{
				ObjectNode out = mapper.createObjectNode();
				out.put("error", "The bank hasn't been opened since login, so the client doesn't know what's in it. "
					+ "Ask the player to open their bank, then try again.");
				return write(out);
			}
			List<ObjectNode> entries = new ArrayList<>();
			long total = 0;
			int distinct = 0;
			for (Item item : bank.getItems())
			{
				if (item.getId() < 0 || item.getQuantity() <= 0)
				{
					continue;
				}
				ItemComposition composition = itemManager.getItemComposition(item.getId());
				if (composition.getPlaceholderTemplateId() != -1)
				{
					continue;
				}
				ObjectNode entry = describe(item);
				long value = entry.path("ge_total").asLong();
				total += value;
				distinct++;
				if (!query.isEmpty() && !entry.path("name").asText().toLowerCase(Locale.ROOT).contains(query))
				{
					continue;
				}
				if (value < minValue)
				{
					continue;
				}
				entries.add(entry);
			}
			entries.sort(Comparator.comparingLong((ObjectNode e) -> e.path("ge_total").asLong()).reversed());

			ObjectNode out = mapper.createObjectNode();
			out.put("source", "RuneLite client (bank as of the last time it was open)");
			out.put("fetched_at", Instant.now().toString());
			out.put("distinct_items", distinct);
			out.put("total_ge_value", total);
			out.put("matching_items", entries.size());
			ArrayNode items = out.putArray("items");
			entries.stream().limit(max).forEach(items::add);
			if (entries.size() > max)
			{
				out.put("note", "Showing the " + max + " most valuable matches of " + entries.size()
					+ ". Narrow with query or min_value, or raise limit.");
			}
			return write(out);
		});
	}

	/** Name, quantity and prices of one stack. Client thread only. */
	private ObjectNode describe(Item item)
	{
		ItemComposition composition = itemManager.getItemComposition(item.getId());
		int priceId = itemManager.canonicalize(item.getId());
		long each = itemManager.getItemPrice(priceId);
		ObjectNode entry = mapper.createObjectNode();
		entry.put("name", composition.getName());
		entry.put("id", item.getId());
		entry.put("quantity", item.getQuantity());
		if (composition.getNote() != -1)
		{
			entry.put("noted", true);
		}
		entry.put("ge_each", each);
		entry.put("ge_total", each * item.getQuantity());
		entry.put("high_alch_each", itemManager.getItemComposition(priceId).getHaPrice());
		return entry;
	}

	/** The hiscores table this account appears on, as the MCP server's account_type names it. */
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

	private String notLoggedIn()
	{
		ObjectNode out = mapper.createObjectNode();
		out.put("error", "The player isn't logged in to the game right now.");
		return write(out);
	}

	private String write(JsonNode node)
	{
		try
		{
			return mapper.writeValueAsString(node);
		}
		catch (Exception e)
		{
			throw new IllegalStateException(e);
		}
	}

	private ObjectNode emptySchema()
	{
		ObjectNode schema = mapper.createObjectNode();
		schema.put("type", "object");
		schema.putObject("properties");
		schema.put("additionalProperties", false);
		return schema;
	}

	private ObjectNode bankSchema()
	{
		ObjectNode schema = emptySchema();
		ObjectNode props = (ObjectNode) schema.get("properties");
		props.putObject("query").put("type", "string")
			.put("description", "Only items whose name contains this text (case-insensitive)");
		props.putObject("min_value").put("type", "integer")
			.put("description", "Only stacks worth at least this many coins in total");
		props.putObject("limit").put("type", "integer")
			.put("description", "Most items to return, most valuable first. Default " + DEFAULT_BANK_LIMIT);
		return schema;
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

	private static class LocalTool implements AssistantTool
	{
		private final String name;
		private final String description;
		private final JsonNode schema;
		private final Function<JsonNode, String> body;

		LocalTool(String name, String description, JsonNode schema, Function<JsonNode, String> body)
		{
			this.name = name;
			this.description = description;
			this.schema = schema;
			this.body = body;
		}

		@Override
		public String name()
		{
			return name;
		}

		@Override
		public String description()
		{
			return description;
		}

		@Override
		public JsonNode inputSchema()
		{
			return schema;
		}

		@Override
		public ToolOutput run(JsonNode input)
		{
			return ToolOutput.ok(body.apply(input));
		}
	}
}
