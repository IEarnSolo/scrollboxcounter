package com.scrollboxinfo;

import com.google.inject.Provides;
import javax.inject.Inject;

import com.scrollboxinfo.data.ClueCountStorage;
import com.scrollboxinfo.overlay.ClueWidgetItemOverlay;
import com.scrollboxinfo.overlay.StackLimitInfoBox;
import com.scrollboxinfo.toa.ToaBankResult;
import com.scrollboxinfo.toa.ToaChestTracker;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.*;
import net.runelite.api.events.*;
import net.runelite.api.widgets.ComponentID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ClientShutdown;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.events.ProfileChanged;
import net.runelite.client.game.ItemManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.components.ColorJButton;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.api.gameval.InventoryID;
import net.runelite.client.ui.overlay.infobox.InfoBox;
import net.runelite.client.ui.overlay.infobox.InfoBoxManager;
import net.runelite.client.util.ColorUtil;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Window;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Deque;
import java.util.*;

@Slf4j
@PluginDescriptor(
	name = "Scroll Box Info",
	description = "Keep track of how many clues you have, your current clue stack limit, and how many clues until next stack limit increase",
	tags = {"scroll", "watson", "case"}
)
public class ScrollBoxInfoPlugin extends Plugin
{
	@Inject
	private Client client;
	@Inject
	private ScrollBoxInfoConfig config;
	@Inject
	private QuestChecker questChecker;
	@Inject
	private ClueCountStorage clueCountStorage;
	@Inject
	private ClueCounter clueCounter;
	@Inject
	private ClueWidgetItemOverlay clueWidgetItemOverlay;
	@Inject
	private OverlayManager overlayManager;
	@Inject
	private ConfigManager configManager;
	@Inject
	private ClueUtils clueUtils;
	@Inject
	private InfoBoxManager infoBoxManager;
	@Inject
	private ItemManager itemManager;
	private StackLimitInfoBox stackInfoBox;
	@Inject
	private ClientThread clientThread;
	@Inject
	private ToaChestTracker toaChestTracker;

	private boolean bankWasOpenLastTick = false;
	private boolean bankIsOpen = false;
	private boolean depositBoxIsOpen = false;
	private boolean depositBoxWasOpenLastTick = false;
	private long lastAccountHash = -1;
	private String lastWorldBucket = "";
	private static final String PLUGIN_VERSION = "1.3.1";
	private static final String CHANGELOG_RESOURCE = "/changelog.md";
	private boolean changelogShownThisSession = false;
	private static final String IGNORE_CONFIG_KEY = "lastSeenChangelogVersion";
	private static final String ACCOUNT_SETTINGS_CONFIG_KEY = "saveSettingsToOsrsAccount";
	private static final String ACCOUNT_SETTINGS_PENDING_KEY = "accountSettingsActivationPending";
	private final Map<ClueTier, Integer> previousInventoryScrollBoxCount = new HashMap<>();
	private final Map<ClueTier, Boolean> previousInventoryClueScrollState = new HashMap<>();
	private final Map<ClueTier, Boolean> previousInventoryChallengeScrollState = new HashMap<>();
	private final Map<ClueTier, Integer> previousBankScrollBoxCount = new HashMap<>();
	private final Map<ClueTier, Boolean> previousBankClueScrollState = new HashMap<>();
	private final Map<ClueTier, Boolean> previousBankChallengeScrollState = new HashMap<>();
	private final Map<ClueTier, Integer> previousTotalClueCounts = new HashMap<>();
	private final Map<ClueTier, StackLimitInfoBox> stackInfoBoxes = new HashMap<>();
	private final Map<ClueTier, Integer> recentlyDropped = new EnumMap<>(ClueTier.class);
	private final Map<ClueTier, Integer> recentlyPickedUp = new EnumMap<>(ClueTier.class);
	private final Map<ClueTier, Boolean> bankScrollFlags = new EnumMap<>(ClueTier.class);
	private boolean inventorySnapshotInitialized;
	private boolean bankSnapshotInitialized;
	private boolean restoringAccountSettings;
	private volatile boolean accountSettingsChoiceOpen;
	private long activeRuneLiteProfileId = -1;
	private final Object lifecycleLock = new Object();
	private volatile boolean pluginActive;
	private volatile long lifecycleGeneration;
	private static final Set<WorldType> SPECIAL_WORLD_TYPES = EnumSet.of(
			WorldType.QUEST_SPEEDRUNNING,
			WorldType.TOURNAMENT_WORLD,
			WorldType.SEASONAL,
			WorldType.DEADMAN
	);

	private void checkAndDisplayInfobox(ClueTier tier, int count, int cap)
	{
		synchronized (lifecycleLock)
		{
			if (!pluginActive)
			{
				log.debug("Skipping {} infobox update because the plugin is inactive: count={}, cap={}", tier, count, cap);
				return;
			}

			if (!config.showFullStackInfobox() || !isTierInfoboxEnabled(tier))
			{
				StackLimitInfoBox box = stackInfoBoxes.remove(tier);
				if (box != null)
				{
					log.debug("Removing {} full-stack infobox because it is disabled", tier);
					infoBoxManager.removeInfoBox(box);
				}
				return;
			}

			StackLimitInfoBox box = stackInfoBoxes.get(tier);

			if (count >= cap)
			{
				if (box == null)
				{
					int clueItemId = clueUtils.getClueItemId(tier);
					BufferedImage image = itemManager.getImage(clueItemId);
					box = new StackLimitInfoBox(image, this, tier, count);
					infoBoxManager.addInfoBox(box);
					stackInfoBoxes.put(tier, box);
					log.debug("Added {} full-stack infobox: count={}, cap={}, lifecycleGeneration={}",
							tier, count, cap, lifecycleGeneration);
				}
			}
			else if (box != null)
			{
				infoBoxManager.removeInfoBox(box);
				stackInfoBoxes.remove(tier);
				log.debug("Removed {} full-stack infobox because the stack is no longer full: count={}, cap={}",
						tier, count, cap);
			}
		}
	}

	private boolean isTierInfoboxEnabled(ClueTier tier) {
		switch (tier) {
			case BEGINNER:
				return config.showBeginnerInfobox();
			case EASY:
				return config.showEasyInfobox();
			case MEDIUM:
				return config.showMediumInfobox();
			case HARD:
				return config.showHardInfobox();
			case ELITE:
				return config.showEliteInfobox();
			case MASTER:
				return config.showMasterInfobox();
			default:
				return true;
		}
	}

	private void sendTotalClueCountsChatMessage()
	{
		for (ClueTier tier : ClueTier.values())
		{
			int current = clueCounter.getClueCounts(tier);
			int cap = StackLimitCalculator.getStackLimit(tier, client);

			String color = (current == cap) ? "ff0000" : "006600"; // red : green
			String message = String.format(
					"<col=%s>%s clue count: %d/%d",
					color,
					ClueUtils.formatTierName(tier),
					current,
					cap
			);

			client.addChatMessage(ChatMessageType.GAMEMESSAGE, "", message, null);
		}
	}

	private void removeAllInfoboxes()
	{
		synchronized (lifecycleLock)
		{
			List<InfoBox> ownedInfoBoxes = new ArrayList<>();
			for (InfoBox infoBox : infoBoxManager.getInfoBoxes())
			{
				if (infoBox instanceof StackLimitInfoBox)
				{
					ownedInfoBoxes.add(infoBox);
				}
			}

			for (InfoBox infoBox : ownedInfoBoxes)
			{
				infoBoxManager.removeInfoBox(infoBox);
			}

			stackInfoBoxes.clear();
			log.debug("Removed {} plugin-owned infobox(es) and cleared local infobox state", ownedInfoBoxes.size());
		}
	}

	private void invokeLaterForCurrentLifecycle(String reason, Runnable task)
	{
		final long scheduledGeneration = lifecycleGeneration;
		log.debug("Queueing client-thread task '{}' for lifecycle generation {}", reason, scheduledGeneration);

		clientThread.invokeLater(() ->
		{
			synchronized (lifecycleLock)
			{
				if (!pluginActive || scheduledGeneration != lifecycleGeneration)
				{
					log.debug("Skipping stale client-thread task '{}': pluginActive={}, scheduledGeneration={}, currentGeneration={}",
							reason, pluginActive, scheduledGeneration, lifecycleGeneration);
					return;
				}

				log.debug("Running client-thread task '{}' for lifecycle generation {}", reason, scheduledGeneration);
				task.run();
			}
		});
	}

	private void refreshInfoboxesNow(String reason)
	{
		log.debug("Refreshing all full-stack infoboxes: reason='{}', lifecycleGeneration={}", reason, lifecycleGeneration);
		for (ClueTier tier : ClueTier.values())
		{
			int count = clueCounter.getClueCounts(tier);
			int cap = StackLimitCalculator.getStackLimit(tier, client);
			checkAndDisplayInfobox(tier, count, cap);
		}
	}

	private void queueInfoboxRefresh(String reason, boolean reloadCounts)
	{
		removeAllInfoboxes();
		invokeLaterForCurrentLifecycle("infobox refresh: " + reason, () ->
		{
			if (reloadCounts)
			{
				log.debug("Reloading persisted clue counts before infobox refresh: reason='{}'", reason);
				loadBankCountsFromConfig();
				loadTotalCountsFromConfig();
				loadBankScrollFlagsFromConfig();
			}
			refreshInfoboxesNow(reason);
		});
	}

	private String getWorldBucket()
	{
		EnumSet<WorldType> worldTypes = client.getWorldType();
		for (WorldType wt : SPECIAL_WORLD_TYPES)
		{
			if (worldTypes.contains(wt))
			{
				return wt.name();
			}
		}
		return "SHARED";
	}

	private String totalKey(ClueTier tier)
	{
		return "total_" + getWorldBucket() + "_" + tier.name();
	}

	private String bankKey(ClueTier tier)
	{
		return "bank_" + getWorldBucket() + "_" + tier.name();
	}

	private String bankFlagKey(ClueTier tier)
	{
		return "hasScrollInBank_" + getWorldBucket() + "_" + tier.name();
	}

	private boolean updateTotalCount(ClueTier tier, int total, String reason)
	{
		int previous = clueCountStorage.getCount(tier);
		if (previous == total)
		{
			return false;
		}

		clueCountStorage.setCount(tier, total);
		configManager.setRSProfileConfiguration("scrollboxinfo", totalKey(tier), total);
		log.debug("Updated {} total clue count: {} -> {}; reason='{}'", tier, previous, total, reason);
		return true;
	}

	private void loadTotalCountsFromConfig()
	{
		for (ClueTier tier : ClueTier.values())
		{
			Integer stored = configManager.getRSProfileConfiguration("scrollboxinfo", totalKey(tier), Integer.class);
			if (stored != null)
			{
				clueCountStorage.setCount(tier, stored);
				log.debug("Loading total count key = {} -> {}", totalKey(tier), stored);
			}
			else
			{
				clueCountStorage.setCount(tier, 0);
				log.debug("Couldn't load total count. Config setting not found. Setting total count to 0.");
			}
		}
	}

	private boolean updateBankCount(ClueTier tier, int bankCount, String reason)
	{
		int previous = clueCountStorage.getBankCount(tier);
		if (previous == bankCount)
		{
			return false;
		}

		clueCountStorage.setBankCount(tier, bankCount);
		configManager.setRSProfileConfiguration("scrollboxinfo", bankKey(tier), bankCount);
		log.debug("Updated {} bank clue count: {} -> {}; reason='{}'", tier, previous, bankCount, reason);
		return true;
	}

	private void loadBankCountsFromConfig()
	{
		for (ClueTier tier : ClueTier.values())
		{
			Integer stored = configManager.getRSProfileConfiguration("scrollboxinfo", bankKey(tier), Integer.class);
			if (stored != null)
			{
				clueCountStorage.setBankCount(tier, stored);
				log.debug("Loading bank count key = {} -> {}", bankKey(tier), stored);
			}
			else
			{
				clueCountStorage.setBankCount(tier, 0);
				log.debug("Couldn't load bank count. Config setting not found. Setting total count to 0.");
			}
		}
	}

	private void loadBankScrollFlagsFromConfig()
	{
		bankScrollFlags.clear();
		for (ClueTier tier : ClueTier.values())
		{
			Boolean stored = configManager.getRSProfileConfiguration("scrollboxinfo", bankFlagKey(tier), Boolean.class);
			boolean value = Boolean.TRUE.equals(stored);
			bankScrollFlags.put(tier, value);
			log.debug("Loaded {} bank scroll flag: {}", tier, value);
		}
	}

	private boolean updateBankScrollFlag(ClueTier tier, boolean value, String reason)
	{
		boolean initialized = bankScrollFlags.containsKey(tier);
		boolean previous = bankScrollFlags.getOrDefault(tier, false);
		if (initialized && previous == value)
		{
			return false;
		}

		bankScrollFlags.put(tier, value);
		configManager.setRSProfileConfiguration("scrollboxinfo", bankFlagKey(tier), value);
		if (initialized)
		{
			log.debug("Updated {} bank scroll flag: {} -> {}; reason='{}'", tier, previous, value, reason);
		}
		else
		{
			log.debug("Initialized {} bank scroll flag to {}; reason='{}'", tier, value, reason);
		}
		return true;
	}

	private void resetContainerSnapshots(String reason)
	{
		inventorySnapshotInitialized = false;
		bankSnapshotInitialized = false;
		previousInventoryScrollBoxCount.clear();
		previousInventoryClueScrollState.clear();
		previousInventoryChallengeScrollState.clear();
		previousBankScrollBoxCount.clear();
		previousBankClueScrollState.clear();
		previousBankChallengeScrollState.clear();
		previousTotalClueCounts.clear();
		bankScrollFlags.clear();
		recentlyPickedUp.clear();
		recentlyDropped.clear();
		log.debug("Reset clue container snapshots: reason='{}'", reason);
	}

	private void showChangelogIfNeeded()
	{
		if (changelogShownThisSession)
		{
			config.setLastSeenChangelogVersion(PLUGIN_VERSION);
			return;
		}

		String lastSeen = config.lastSeenChangelogVersion();

		if (lastSeen.isEmpty())
		{
			changelogShownThisSession = true;
			config.setLastSeenChangelogVersion(PLUGIN_VERSION);
			return;
		}

		if (PLUGIN_VERSION.equals(lastSeen))
		{
			changelogShownThisSession = true;
			return;
		}

		Map<String, List<String>> changelog = loadChangelogFromResource();
		if (changelog.isEmpty())
		{
			changelogShownThisSession = true;
			config.setLastSeenChangelogVersion(PLUGIN_VERSION);
			return;
		}

		List<String> toShowVersions = new ArrayList<>();
		for (String version : changelog.keySet())
		{
			if (version.equals(lastSeen))
			{
				break;
			}
			toShowVersions.add(version);
		}

		if (toShowVersions.isEmpty())
		{
			changelogShownThisSession = true;
			config.setLastSeenChangelogVersion(PLUGIN_VERSION);
			return;
		}

		client.addChatMessage(ChatMessageType.GAMEMESSAGE, "", "<col=0051c9>Scroll Box Info Updated", null);
		for (String version : toShowVersions)
		{
			client.addChatMessage(ChatMessageType.GAMEMESSAGE, "", "<col=0051c9>v" + version + ":", null);
			List<String> lines = changelog.get(version);
			for (String line : lines)
			{
				client.addChatMessage(ChatMessageType.GAMEMESSAGE, "", "  <col=0051c9>" + line, null);
			}
		}

		changelogShownThisSession = true;
		config.setLastSeenChangelogVersion(PLUGIN_VERSION);
	}

	private Map<String, List<String>> loadChangelogFromResource()
	{
		Map<String, List<String>> out = new LinkedHashMap<>();
		try (InputStream is = getClass().getResourceAsStream(CHANGELOG_RESOURCE))
		{
			if (is == null)
			{
				log.debug("Changelog resource not found at {}", CHANGELOG_RESOURCE);
				return Collections.emptyMap();
			}

			BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
			String line;
			String currentVersion = null;
			List<String> currentLines = null;

			while ((line = r.readLine()) != null)
			{
				line = line.trim();
				if (line.startsWith("## "))
				{
					if (currentVersion != null && currentLines != null)
					{
						out.put(currentVersion, currentLines);
					}
					currentVersion = line.substring(3).trim();
					currentLines = new ArrayList<>();
				}
				else
				{
					if (currentVersion != null)
					{
						if (!line.isEmpty())
						{
							currentLines.add(line);
						}
					}
				}
			}

			if (currentVersion != null && currentLines != null)
			{
				out.put(currentVersion, currentLines);
			}
		}
		catch (IOException ex)
		{
			log.warn("Failed to read changelog resource", ex);
			return Collections.emptyMap();
		}

		return out;
	}

	private void saveCurrentSettingsForWorld(long accountHash, String worldBucket)
	{
		saveCurrentSettingsForWorld(accountHash, worldBucket, null);
	}

	private void saveCurrentSettingsForWorld(long accountHash, String worldBucket, String changedKey)
	{
		if (!config.saveSettingsToOsrsAccount())
		{
			log.debug("Account-based settings are disabled; RuneLite profile settings remain authoritative");
			return;
		}

		if (config.accountSettingsActivationPending())
		{
			log.debug("Account-settings activation is awaiting a choice; skipping snapshot save for account={} and worldBucket='{}'",
					accountHash, worldBucket);
			return;
		}

		if (accountHash == -1 || worldBucket == null || worldBucket.isEmpty())
		{
			log.debug("saveCurrentSettingsForWorld called but no valid account/world state (accountHash={}, worldBucket='{}') - skipping save",
					accountHash, worldBucket);
			return;
		}

		final String group = "scrollboxinfo";
		// If a single key changed, only save that one (unless it's the ignored key)
		if (changedKey != null)
		{
			if (isAccountSnapshotExcludedKey(changedKey))
			{
				log.debug("Skipping RS-profile save for ignored key '{}'", changedKey);
				return;
			}

			Object value = getCurrentSettingValue(changedKey);
			if (value == null)
			{
				log.debug("SKIP saving changed key '{}': no readable config value", changedKey);
				return;
			}

			final String compositeKey = "settings_" + worldBucket + "_" + changedKey;
			configManager.setRSProfileConfiguration(group, compositeKey, value);
			log.debug("Saved single setting [{}] = '{}' -> stored as RS-profile key '{}'", changedKey, value, compositeKey);
			return;
		}

		int saved = 0;
		log.debug("=== BEGIN SAVING SETTINGS for worldBucket='{}' (accountHash={}) ===", worldBucket, accountHash);

		for (Method method : ScrollBoxInfoConfig.class.getMethods())
		{
			ConfigItem item = method.getAnnotation(ConfigItem.class);
			if (item == null || method.getParameterCount() != 0)
			{
				continue;
			}

			String key = item.keyName();
			if (isAccountSnapshotExcludedKey(key))
			{
				log.debug("Skipping ignored key '{}' while saving snapshot", key);
				continue;
			}

			Object value = getCurrentSettingValue(method, key);
			if (value == null)
			{
				log.debug("SKIP: '{}' has no readable config value.", key);
				continue;
			}

			String compositeKey = "settings_" + worldBucket + "_" + key;
			configManager.setRSProfileConfiguration(group, compositeKey, value);
			log.debug("Saved [{}] = '{}' -> stored as '{}'", key, value, compositeKey);
			saved++;
		}

		log.debug("=== END SAVING SETTINGS for worldBucket='{}' - {} keys saved. ===", worldBucket, saved);
	}

	private Object getCurrentSettingValue(String key)
	{
		for (Method method : ScrollBoxInfoConfig.class.getMethods())
		{
			ConfigItem item = method.getAnnotation(ConfigItem.class);
			if (item != null && method.getParameterCount() == 0 && item.keyName().equals(key))
			{
				return getCurrentSettingValue(method, key);
			}
		}

		log.debug("No config getter found for key '{}'", key);
		return null;
	}

	private boolean isAccountSnapshotExcludedKey(String key)
	{
		return IGNORE_CONFIG_KEY.equals(key)
				|| ACCOUNT_SETTINGS_CONFIG_KEY.equals(key)
				|| ACCOUNT_SETTINGS_PENDING_KEY.equals(key);
	}

	private Object getCurrentSettingValue(Method method, String key)
	{
		try
		{
			return method.invoke(config);
		}
		catch (ReflectiveOperationException ex)
		{
			log.warn("Unable to read current config value for key '{}'", key, ex);
			return null;
		}
	}

	private boolean hasAccountSettingsSnapshot(String worldBucket)
	{
		for (Method method : ScrollBoxInfoConfig.class.getMethods())
		{
			ConfigItem item = method.getAnnotation(ConfigItem.class);
			if (item == null || method.getParameterCount() != 0)
			{
				continue;
			}

			String key = item.keyName();
			if (isAccountSnapshotExcludedKey(key))
			{
				continue;
			}

			String compositeKey = "settings_" + worldBucket + "_" + key;
			if (configManager.getRSProfileConfiguration("scrollboxinfo", compositeKey) != null)
			{
				return true;
			}
		}

		return false;
	}

	private boolean accountSettingsSnapshotDiffers(String worldBucket)
	{
		for (Method method : ScrollBoxInfoConfig.class.getMethods())
		{
			ConfigItem item = method.getAnnotation(ConfigItem.class);
			if (item == null || method.getParameterCount() != 0)
			{
				continue;
			}

			String key = item.keyName();
			if (isAccountSnapshotExcludedKey(key))
			{
				continue;
			}

			String compositeKey = "settings_" + worldBucket + "_" + key;
			if (configManager.getRSProfileConfiguration("scrollboxinfo", compositeKey) == null)
			{
				continue;
			}

			Object currentValue = getCurrentSettingValue(method, key);
			Object accountValue = configManager.getRSProfileConfiguration(
					"scrollboxinfo", compositeKey, method.getGenericReturnType());
			if (!Objects.equals(currentValue, accountValue))
			{
				log.debug("Account-settings conflict detected for key '{}': RuneLite profile value='{}', account snapshot value='{}'",
						key, currentValue, accountValue);
				return true;
			}
		}

		return false;
	}

	private String getWorldBucketDisplayName(String worldBucket)
	{
		if ("SHARED".equals(worldBucket))
		{
			return "Normal worlds";
		}

		return worldBucket.charAt(0) + worldBucket.substring(1).toLowerCase(Locale.ROOT).replace('_', ' ') + " worlds";
	}

	private void requestAccountSettingsActivation(long accountHash, String worldBucket)
	{
		if (!hasAccountSettingsSnapshot(worldBucket))
		{
			log.debug("Account-based settings enabled with no existing snapshot; creating one from the current RuneLite profile settings");
			config.setAccountSettingsActivationPending(false);
			saveCurrentSettingsForWorld(accountHash, worldBucket);
			return;
		}

		if (!accountSettingsSnapshotDiffers(worldBucket))
		{
			log.debug("Existing account settings match the current RuneLite profile; loading and completing the snapshot without prompting");
			config.setAccountSettingsActivationPending(false);
			loadSettingsForWorld(accountHash, worldBucket);
			saveCurrentSettingsForWorld(accountHash, worldBucket);
			return;
		}

		showAccountSettingsConflictPrompt(accountHash, worldBucket);
	}

	private void showAccountSettingsConflictPrompt(long accountHash, String worldBucket)
	{
		if (accountSettingsChoiceOpen)
		{
			log.debug("Account-settings choice is already open; keeping activation pending for account={} and worldBucket='{}'",
					accountHash, worldBucket);
			return;
		}

		accountSettingsChoiceOpen = true;
		final long requestedProfileId = activeRuneLiteProfileId;
		final long requestedLifecycleGeneration = lifecycleGeneration;
		Player localPlayer = client.getLocalPlayer();
		final String accountName = localPlayer == null || localPlayer.getName() == null
				? "this OSRS account"
				: localPlayer.getName();
		final String[] messageLines = {
				"Different plugin settings already exist for " + accountName
						+ " on " + getWorldBucketDisplayName(worldBucket) + ".",
				"Which settings would you like to use?"
		};
		final String[] options = {
				"Use OSRS account settings",
				"Replace with current settings",
				"Cancel"
		};

		log.debug("Opening account-settings conflict choice for profile={}, account={}, worldBucket='{}', lifecycleGeneration={}",
				requestedProfileId, accountHash, worldBucket, requestedLifecycleGeneration);
		SwingUtilities.invokeLater(() ->
		{
			final int choice;
			try
			{
				choice = showAccountSettingsConflictDialog(messageLines, options);
			}
			catch (RuntimeException ex)
			{
				log.warn("Unable to show the account-settings conflict choice; activation will remain pending", ex);
				accountSettingsChoiceOpen = false;
				return;
			}

			clientThread.invokeLater(() -> resolveAccountSettingsConflict(
					choice,
					requestedProfileId,
					requestedLifecycleGeneration,
					accountHash,
					worldBucket));
		});
	}

	private int showAccountSettingsConflictDialog(String[] messageLines, String[] options)
	{
		final int[] choice = {JOptionPane.CLOSED_OPTION};
		JDialog dialog = new JDialog((java.awt.Frame) null, "Scroll Box Info settings", true);
		dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
		dialog.setResizable(false);

		JPanel content = new JPanel(new BorderLayout(12, 0));
		content.setBorder(new EmptyBorder(14, 14, 14, 14));
		Icon questionIcon = UIManager.getIcon("OptionPane.questionIcon");
		if (questionIcon != null)
		{
			JLabel iconLabel = new JLabel(questionIcon);
			iconLabel.setVerticalAlignment(SwingConstants.TOP);
			content.add(iconLabel, BorderLayout.WEST);
		}

		JPanel body = new JPanel();
		body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
		for (int i = 0; i < messageLines.length; i++)
		{
			JLabel line = new JLabel(messageLines[i]);
			line.setAlignmentX(Component.CENTER_ALIGNMENT);
			line.setHorizontalAlignment(SwingConstants.CENTER);
			line.setMaximumSize(new Dimension(Integer.MAX_VALUE, line.getPreferredSize().height));
			body.add(line);
			if (i < messageLines.length - 1)
			{
				body.add(Box.createVerticalStrut(16));
			}
		}
		body.add(Box.createVerticalStrut(14));

		JPanel buttons = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 0));
		buttons.setAlignmentX(Component.CENTER_ALIGNMENT);
		for (int i = 0; i < options.length; i++)
		{
			final int selectedChoice = i;
			JButton button = new JButton(options[i]);
			button.addActionListener(event ->
			{
				choice[0] = selectedChoice;
				dialog.dispose();
			});
			buttons.add(button);
			if (i == 0)
			{
				dialog.getRootPane().setDefaultButton(button);
			}
		}
		body.add(buttons);
		content.add(body, BorderLayout.CENTER);

		dialog.setContentPane(content);
		dialog.pack();
		dialog.setLocationRelativeTo(null);
		log.debug("Showing account-settings choice dialog at packed size {}x{}",
				dialog.getWidth(), dialog.getHeight());
		dialog.setVisible(true);
		return choice[0];
	}

	private void resolveAccountSettingsConflict(
			int choice,
			long requestedProfileId,
			long requestedLifecycleGeneration,
			long accountHash,
			String worldBucket)
	{
		accountSettingsChoiceOpen = false;

		if (!pluginActive || requestedLifecycleGeneration != lifecycleGeneration)
		{
			log.debug("Ignoring account-settings choice because the plugin lifecycle changed: requestedGeneration={}, currentGeneration={}, pluginActive={}",
					requestedLifecycleGeneration, lifecycleGeneration, pluginActive);
			return;
		}

		if (requestedProfileId != activeRuneLiteProfileId)
		{
			log.debug("Ignoring stale account-settings choice because the RuneLite profile changed: requestedProfile={}, activeProfile={}",
					requestedProfileId, activeRuneLiteProfileId);
			retryPendingAccountSettingsActivation();
			return;
		}

		if (!config.saveSettingsToOsrsAccount() || !config.accountSettingsActivationPending())
		{
			log.debug("Ignoring account-settings choice because activation is no longer pending: enabled={}, pending={}",
					config.saveSettingsToOsrsAccount(), config.accountSettingsActivationPending());
			return;
		}

		if (choice == 2 || choice == JOptionPane.CLOSED_OPTION)
		{
			log.debug("Account-settings activation canceled; disabling account storage for RuneLite profile {}",
					activeRuneLiteProfileId);
			config.setAccountSettingsActivationPending(false);
			configManager.setConfiguration("scrollboxinfo", ACCOUNT_SETTINGS_CONFIG_KEY, false);
			refreshVisibleAccountSettingsControls();
			return;
		}

		if (client.getGameState() != GameState.LOGGED_IN
				|| accountHash != lastAccountHash
				|| !worldBucket.equals(lastWorldBucket))
		{
			log.debug("Deferring account-settings choice because the account/world context changed: requestedAccount={}, activeAccount={}, requestedWorld='{}', activeWorld='{}', gameState={}",
					accountHash, lastAccountHash, worldBucket, lastWorldBucket, client.getGameState());
			retryPendingAccountSettingsActivation();
			return;
		}

		config.setAccountSettingsActivationPending(false);
		if (choice == 0)
		{
			log.debug("Using the existing OSRS account settings for account={} and worldBucket='{}'", accountHash, worldBucket);
			loadSettingsForWorld(accountHash, worldBucket);
			refreshVisibleAccountSettingsControls();
			saveCurrentSettingsForWorld(accountHash, worldBucket);
		}
		else if (choice == 1)
		{
			log.debug("Replacing the OSRS account settings with the current RuneLite profile settings for account={} and worldBucket='{}'",
					accountHash, worldBucket);
			saveCurrentSettingsForWorld(accountHash, worldBucket);
		}
	}

	private void refreshVisibleAccountSettingsControls()
	{
		SwingUtilities.invokeLater(() ->
		{
			int refreshed = 0;
			for (Window window : Window.getWindows())
			{
				if (window.isVisible())
				{
					refreshed += refreshAccountSettingsControlsIn(window, getVisibleConfigMethodsByName());
				}
			}

			log.debug("Refreshed {} visible Scroll Box Info setting control(s) from the effective configuration", refreshed);
		});
	}

	private Map<String, Deque<Method>> getVisibleConfigMethodsByName()
	{
		List<Method> methods = new ArrayList<>();
		for (Method method : ScrollBoxInfoConfig.class.getMethods())
		{
			ConfigItem item = method.getAnnotation(ConfigItem.class);
			if (item != null && !item.hidden() && method.getParameterCount() == 0)
			{
				methods.add(method);
			}
		}
		methods.sort(Comparator.comparingInt(method -> method.getAnnotation(ConfigItem.class).position()));

		Map<String, Deque<Method>> methodsByName = new HashMap<>();
		for (Method method : methods)
		{
			String name = method.getAnnotation(ConfigItem.class).name();
			methodsByName.computeIfAbsent(name, ignored -> new ArrayDeque<>()).add(method);
		}
		return methodsByName;
	}

	private int refreshAccountSettingsControlsIn(Container container, Map<String, Deque<Method>> methodsByName)
	{
		JLabel settingLabel = null;
		Component settingControl = null;
		for (Component component : container.getComponents())
		{
			if (component instanceof JLabel && methodsByName.containsKey(((JLabel) component).getText()))
			{
				settingLabel = (JLabel) component;
			}
			else if (component instanceof JCheckBox
					|| component instanceof JComboBox
					|| component instanceof ColorJButton)
			{
				settingControl = component;
			}
		}

		int refreshed = 0;
		if (settingLabel != null && settingControl != null)
		{
			Deque<Method> matchingMethods = methodsByName.get(settingLabel.getText());
			Method method = matchingMethods == null ? null : matchingMethods.pollFirst();
			if (method != null)
			{
				Object value = getCurrentSettingValue(method, method.getAnnotation(ConfigItem.class).keyName());
				if (refreshAccountSettingsControl(settingControl, value))
				{
					refreshed++;
				}
			}
		}

		for (Component component : container.getComponents())
		{
			if (component instanceof Container)
			{
				refreshed += refreshAccountSettingsControlsIn((Container) component, methodsByName);
			}
		}
		return refreshed;
	}

	private boolean refreshAccountSettingsControl(Component control, Object value)
	{
		if (control instanceof JCheckBox && value instanceof Boolean)
		{
			((JCheckBox) control).setSelected((Boolean) value);
		}
		else if (control instanceof JComboBox && value instanceof Enum)
		{
			((JComboBox<?>) control).setSelectedItem(value);
		}
		else if (control instanceof ColorJButton && value instanceof java.awt.Color)
		{
			java.awt.Color color = (java.awt.Color) value;
			ColorJButton button = (ColorJButton) control;
			button.setColor(color);
			button.setText("#" + ColorUtil.colorToHexCode(color).toUpperCase(Locale.ROOT));
		}
		else
		{
			return false;
		}

		control.revalidate();
		control.repaint();
		return true;
	}

	private void retryPendingAccountSettingsActivation()
	{
		if (client.getGameState() == GameState.LOGGED_IN
				&& config.saveSettingsToOsrsAccount()
				&& config.accountSettingsActivationPending()
				&& lastAccountHash != -1
				&& lastWorldBucket != null
				&& !lastWorldBucket.isEmpty())
		{
			requestAccountSettingsActivation(lastAccountHash, lastWorldBucket);
		}
	}

	private void applyAccountSettingsForContext(long accountHash, String worldBucket)
	{
		if (!config.saveSettingsToOsrsAccount())
		{
			return;
		}

		if (config.accountSettingsActivationPending())
		{
			log.debug("Applying queued account-settings activation to account={} and worldBucket='{}'",
					accountHash, worldBucket);
			requestAccountSettingsActivation(accountHash, worldBucket);
		}
		else
		{
			loadSettingsForWorld(accountHash, worldBucket);
		}
	}

	private void loadSettingsForWorld(long accountHash, String worldBucket)
	{
		if (!config.saveSettingsToOsrsAccount())
		{
			log.debug("Account-based settings are disabled; keeping settings from RuneLite profile {}",
					activeRuneLiteProfileId);
			return;
		}

		int restored = 0;

		log.debug("=== BEGIN LOADING SETTINGS for worldBucket='{}' (accountHash={}) ===", worldBucket, accountHash);

		restoringAccountSettings = true;
		try
		{
			for (Method method : ScrollBoxInfoConfig.class.getMethods())
			{
				ConfigItem item = method.getAnnotation(ConfigItem.class);
				if (item == null || method.getParameterCount() != 0)
				{
					continue;
				}

				String key = item.keyName();
				if (isAccountSnapshotExcludedKey(key))
				{
					log.debug("Skipping ignored key '{}' while loading snapshot", key);
					continue;
				}

				String compositeKey = "settings_" + worldBucket + "_" + key;
				String storedValue = configManager.getRSProfileConfiguration("scrollboxinfo", compositeKey, String.class);
				if (storedValue == null)
				{
					log.debug("NO SNAPSHOT for '{}'", compositeKey);
					continue;
				}

				configManager.setConfiguration("scrollboxinfo", key, storedValue);
				log.debug("Restored [{}] = '{}' from '{}'", key, storedValue, compositeKey);
				restored++;
			}
		}
		finally
		{
			restoringAccountSettings = false;
		}

		log.debug("=== END LOADING SETTINGS for worldBucket='{}' - {} keys restored. ===", worldBucket, restored);
	}

	// Temporary clean up of old unused keys
	private void removeLegacyKeys()
	{
		final String[] perTierPrefixes = new String[] {
				"total",
				"banked",
				"hasClueOrChallengeScrollInBank",
				"highlightWhenCapped",
				"greeting"
		};

		int removedCount = 0;
		int notFoundCount = 0;

		for (ClueTier tier : ClueTier.values())
		{
			String tierName = tier.name();
			for (String prefix : perTierPrefixes)
			{
				String key;
				if (prefix.equals("hasClueOrChallengeScrollInBank"))
				{
					key = prefix + "_" + tierName;
				}
				else if (prefix.equals("highlightWhenCapped") || prefix.equals("greeting"))
				{
					key = prefix;
				}
				else
				{
					key = prefix + tierName.substring(0, 1) + tierName.substring(1).toLowerCase();
				}

				try
				{
					configManager.unsetConfiguration("scrollboxinfo", key);
				}
				catch (Exception ex)
				{
					log.debug("unsetConfiguration threw for key '{}': {}", key, ex.toString());
				}

				try
				{
					configManager.unsetRSProfileConfiguration("scrollboxinfo", key);
				}
				catch (Exception ex)
				{
					log.debug("unsetRSProfileConfiguration threw for key '{}': {}", key, ex.toString());
				}

				String globalVal = configManager.getConfiguration("scrollboxinfo", key);
				String rsVal = configManager.getRSProfileConfiguration("scrollboxinfo", key);

				if (globalVal == null && rsVal == null)
				{
					log.debug("Removed legacy key '{}': global=null rs=null", key);
					removedCount++;
				}
				else
				{
					log.debug("Legacy key '{}' still present after unset: global='{}' rs='{}' - skipping", key, globalVal, rsVal);
					notFoundCount++;
				}
			}
		}

		for (ClueTier tier : ClueTier.values())
		{
			String explicitKey = "hasClueOrChallengeScrollInBank_" + tier.name();
			try
			{
				configManager.unsetConfiguration("scrollboxinfo", explicitKey);
				configManager.unsetRSProfileConfiguration("scrollboxinfo", explicitKey);
			}
			catch (Exception ex)
			{
				log.debug("unset threw for explicit legacy key '{}': {}", explicitKey, ex.toString());
			}

			String globalVal = configManager.getConfiguration("scrollboxinfo", explicitKey);
			String rsVal = configManager.getRSProfileConfiguration("scrollboxinfo", explicitKey);

			if (globalVal == null && rsVal == null)
			{
				log.debug("Removed explicit legacy key '{}': global=null rs=null", explicitKey);
				removedCount++;
			}
			else
			{
				log.debug("Explicit legacy key '{}' still present after unset: global='{}' rs='{}'", explicitKey, globalVal, rsVal);
				notFoundCount++;
			}
		}

		String bareKey = "hasClueOrChallengeScrollInBank";
		try
		{
			configManager.unsetConfiguration("scrollboxinfo", bareKey);
		}
		catch (Exception ex)
		{
			log.debug("unsetConfiguration threw for bare legacy key '{}': {}", bareKey, ex.toString());
		}

		try
		{
			configManager.unsetRSProfileConfiguration("scrollboxinfo", bareKey);
		}
		catch (Exception ex)
		{
			log.debug("unsetRSProfileConfiguration threw for bare legacy key '{}': {}", bareKey, ex.toString());
		}

		String globalBare = configManager.getConfiguration("scrollboxinfo", bareKey);
		String rsBare = configManager.getRSProfileConfiguration("scrollboxinfo", bareKey);

		if (globalBare == null && rsBare == null)
		{
			log.debug("Removed bare legacy key '{}': global=null rs=null", bareKey);
			removedCount++;
		}
		else
		{
			log.debug("Bare legacy key '{}' still present after unset: global='{}' rs='{}'", bareKey, globalBare, rsBare);
			notFoundCount++;
		}

		log.debug("Legacy cleanup finished. removed={}, notRemoved/remaining={}", removedCount, notFoundCount);
	}

	@Override
	protected void startUp() throws Exception
	{
		synchronized (lifecycleLock)
		{
			pluginActive = true;
			lifecycleGeneration++;
			log.debug("Starting plugin lifecycle generation {}", lifecycleGeneration);
		}
		if (configManager.getProfile() != null)
		{
			activeRuneLiteProfileId = configManager.getProfile().getId();
			log.debug("Initialized active RuneLite profile ID to {}", activeRuneLiteProfileId);
		}
		resetContainerSnapshots("plugin startup");
		loadBankCountsFromConfig();
		loadTotalCountsFromConfig();
		loadBankScrollFlagsFromConfig();
		overlayManager.add(clueWidgetItemOverlay);
		removeLegacyKeys();
		//cleanupScrollboxinfoKeys(false);
	}

	@Override
	protected void shutDown() throws Exception
	{
		synchronized (lifecycleLock)
		{
			pluginActive = false;
			lifecycleGeneration++;
			log.debug("Invalidated plugin lifecycle during shutdown; new generation={}", lifecycleGeneration);
		}
		toaChestTracker.reset("plugin shutdown");
		removeAllInfoboxes();
		overlayManager.remove(clueWidgetItemOverlay);
		clueWidgetItemOverlay.resetMarkedStacks();
	}

	@Subscribe
	public void onClientShutdown(ClientShutdown event)
	{
		GameState state = client.getGameState();

		if (state == GameState.LOGGED_IN)
		{
			saveCurrentSettingsForWorld(lastAccountHash, lastWorldBucket);
		}
	}

	@Subscribe
	public void onProfileChanged(ProfileChanged event)
	{
		long previousProfileId = activeRuneLiteProfileId;
		activeRuneLiteProfileId = configManager.getProfile() == null
				? -1
				: configManager.getProfile().getId();
		log.debug("RuneLite profile changed: {} -> {}; accountSettingsEnabled={}",
				previousProfileId, activeRuneLiteProfileId, config.saveSettingsToOsrsAccount());
		resetContainerSnapshots("RuneLite profile changed");
		removeAllInfoboxes();
		invokeLaterForCurrentLifecycle("reload state after RuneLite profile changed", () ->
		{
			if (client.getGameState() == GameState.LOGGED_IN
					&& lastAccountHash != -1
					&& lastWorldBucket != null
					&& !lastWorldBucket.isEmpty())
			{
				applyAccountSettingsForContext(lastAccountHash, lastWorldBucket);
			}

			loadBankCountsFromConfig();
			loadTotalCountsFromConfig();
			loadBankScrollFlagsFromConfig();
			refreshInfoboxesNow("RuneLite profile changed");
		});
	}

	@Subscribe
	public void onVarbitChanged(VarbitChanged varbitChanged)
	{
		if (StackLimitCalculator.SCROLL_VARBITS.contains(varbitChanged.getVarbitId()))
		{
			queueInfoboxRefresh("scroll-case varbit changed: " + varbitChanged.getVarbitId(), false);
		}
	}

	@Subscribe
	public void onConfigChanged(ConfigChanged event)
	{
		if (!event.getGroup().equals("scrollboxinfo") || event.getProfile() != null)
			return;

		long currentRuneLiteProfileId = configManager.getProfile() == null
				? -1
				: configManager.getProfile().getId();
		boolean runeLiteProfileSwitchInProgress = activeRuneLiteProfileId != -1
				&& currentRuneLiteProfileId != -1
				&& currentRuneLiteProfileId != activeRuneLiteProfileId;
		GameState state = client.getGameState();

		if (ACCOUNT_SETTINGS_CONFIG_KEY.equals(event.getKey()))
		{
			if (runeLiteProfileSwitchInProgress)
			{
				log.debug("Deferring account-settings toggle handling until RuneLite profile switch completes: {} -> {}",
						activeRuneLiteProfileId, currentRuneLiteProfileId);
			}
			else if (config.saveSettingsToOsrsAccount())
			{
				if (state == GameState.LOGGED_IN && lastAccountHash != -1 && !lastWorldBucket.isEmpty())
				{
					config.setAccountSettingsActivationPending(true);
					requestAccountSettingsActivation(lastAccountHash, lastWorldBucket);
				}
				else
				{
					config.setAccountSettingsActivationPending(true);
					log.debug("Account-based settings enabled while no OSRS account is active; queued activation for the next account context");
				}
			}
			else
			{
				config.setAccountSettingsActivationPending(false);
				log.debug("Account-based settings disabled; settings will remain managed by RuneLite profile {}",
						currentRuneLiteProfileId);
			}
		}
		else if (state == GameState.LOGGED_IN
				&& config.saveSettingsToOsrsAccount()
				&& !config.accountSettingsActivationPending()
				&& !restoringAccountSettings
				&& !runeLiteProfileSwitchInProgress)
		{
			if (lastAccountHash != -1 && lastWorldBucket != null && !lastWorldBucket.isEmpty())
			{
				saveCurrentSettingsForWorld(lastAccountHash, lastWorldBucket, event.getKey());
			}
			else
			{
				log.debug("onConfigChanged: logged in but no lastAccountHash/lastWorldBucket available; skipping save for key '{}'", event.getKey());
			}
		}
		else if (runeLiteProfileSwitchInProgress && config.saveSettingsToOsrsAccount())
		{
			log.debug("Skipping account snapshot for key '{}' while RuneLite profile changes from {} to {}",
					event.getKey(), activeRuneLiteProfileId, currentRuneLiteProfileId);
		}

		if (event.getKey().equals("markFullStack") && !config.markFullStack())
		{
			clueWidgetItemOverlay.resetMarkedStacks();
		}

		if (event.getKey().equals("showFullStackInfobox")
				|| event.getKey().equals("showBeginnerInfobox")
				|| event.getKey().equals("showEasyInfobox")
				|| event.getKey().equals("showMediumInfobox")
				|| event.getKey().equals("showHardInfobox")
				|| event.getKey().equals("showEliteInfobox")
				|| event.getKey().equals("showMasterInfobox"))
		{
			queueInfoboxRefresh("infobox configuration changed: " + event.getKey(), false);
		}
	}

	// TODO: Decide whether account-based settings changed while logged out should be staged for the next account.
	// RuneLite saves them to the active RuneLite profile, but there is no reliable OSRS profile to snapshot until login.
	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		GameState state = event.getGameState();

		log.debug("Gamestate: {}", state);

		if (state == GameState.HOPPING)
		{
			if (lastAccountHash != -1 && !lastWorldBucket.isEmpty())
			{
				log.debug("GameState HOPPING: saving settings for previous account/world before hop (account={}, world={})",
						lastAccountHash, lastWorldBucket);
				saveCurrentSettingsForWorld(lastAccountHash, lastWorldBucket);
			}
			return;
		}

		if (state == GameState.LOGGED_IN)
		{
			long currentAccountHash = client.getAccountHash();
			String currentWorldBucket = getWorldBucket();

			boolean accountChanged = currentAccountHash != lastAccountHash;
			boolean worldChanged = !currentWorldBucket.equals(lastWorldBucket);

			if (!accountChanged && !worldChanged)
			{
				log.debug("LOGGED_IN fired but account/world unchanged, skipping load.");
				return;
			}

			lastAccountHash = currentAccountHash;
			lastWorldBucket = currentWorldBucket;
			resetContainerSnapshots("account or world changed");

			log.debug("Detected account or world change. Account: {}, WorldBucket: {}", currentAccountHash, currentWorldBucket);

			invokeLaterForCurrentLifecycle("load account/world state after login", () ->
			{
				applyAccountSettingsForContext(currentAccountHash, currentWorldBucket);
				showChangelogIfNeeded();
				loadBankCountsFromConfig();
				loadTotalCountsFromConfig();
				loadBankScrollFlagsFromConfig();
				removeLegacyKeys();
				refreshInfoboxesNow("account or world changed after login");
			});
		}
		else if (state == GameState.LOGIN_SCREEN)
		{
			toaChestTracker.reset("login screen");
			if (lastAccountHash != -1 && !lastWorldBucket.isEmpty())
			{
				log.debug("LOGIN_SCREEN: saving settings for account={}, world={} before logout", lastAccountHash, lastWorldBucket);
				saveCurrentSettingsForWorld(lastAccountHash, lastWorldBucket);
			}

			lastAccountHash = -1;
			lastWorldBucket = "";
			resetContainerSnapshots("login screen");
		}
	}

	@Subscribe
	public void onGameTick(GameTick tick)
	{
		toaChestTracker.onGameTick(client.getTickCount()).ifPresent(this::applyToaBankResult);

		bankWasOpenLastTick = bankIsOpen;
		depositBoxWasOpenLastTick = depositBoxIsOpen;

		Widget bankWidget = client.getWidget(ComponentID.BANK_CONTAINER);
		bankIsOpen = bankWidget != null && !bankWidget.isHidden();

		Widget depositBoxWidget = client.getWidget(ComponentID.DEPOSIT_BOX_INVENTORY_ITEM_CONTAINER);
		depositBoxIsOpen = depositBoxWidget != null && !depositBoxWidget.isHidden();
	}

	@Subscribe
	public void onMenuOptionClicked(MenuOptionClicked event)
	{
		toaChestTracker.onMenuOptionClicked(event);
	}

	@Subscribe
	public void onWidgetLoaded(WidgetLoaded event)
	{
		toaChestTracker.onWidgetLoaded(event);
	}

	@Subscribe
	public void onCommandExecuted(CommandExecuted event)
	{
		toaChestTracker.onCommandExecuted(event);
	}

	@Subscribe
	public void onWidgetClosed(WidgetClosed event)
	{
		toaChestTracker.onWidgetClosed(event);
	}

	@Subscribe
	public void onItemContainerChanged(ItemContainerChanged event)
	{
		toaChestTracker.onItemContainerChanged(event).ifPresent(this::applyToaBankResult);

		int containerId = event.getContainerId();
		if (containerId != InventoryID.INV && containerId != InventoryID.BANK)
		{
			recentlyPickedUp.clear();
			recentlyDropped.clear();
			return;
		}

		ItemContainer inventoryContainer = containerId == InventoryID.INV
				? event.getItemContainer()
				: client.getItemContainer(InventoryID.INV);
		ItemContainer bankContainer = containerId == InventoryID.BANK
				? event.getItemContainer()
				: client.getItemContainer(InventoryID.BANK);
		Map<ClueTier, ClueCounts> inventoryCounts = clueCounter.getClueCounts(inventoryContainer);
		Map<ClueTier, ClueCounts> bankCounts = bankContainer == null
				? Collections.emptyMap()
				: clueCounter.getClueCounts(bankContainer);
		EnumSet<ClueTier> changedTiers = EnumSet.noneOf(ClueTier.class);

		for (ClueTier tier : ClueTier.values())
		{
			ClueCounts inventory = inventoryCounts.get(tier);
			ClueCounts previousInventory = new ClueCounts(
					previousInventoryScrollBoxCount.getOrDefault(tier, 0),
					previousInventoryClueScrollState.getOrDefault(tier, false),
					previousInventoryChallengeScrollState.getOrDefault(tier, false)
			);
			if (!inventorySnapshotInitialized || !inventory.equals(previousInventory))
			{
				changedTiers.add(tier);
			}

			if (bankContainer != null)
			{
				ClueCounts bank = bankCounts.get(tier);
				ClueCounts previousBank = new ClueCounts(
						previousBankScrollBoxCount.getOrDefault(tier, 0),
						previousBankClueScrollState.getOrDefault(tier, false),
						previousBankChallengeScrollState.getOrDefault(tier, false)
				);
				if (!bankSnapshotInitialized || !bank.equals(previousBank))
				{
					changedTiers.add(tier);
				}
			}
		}

		if (changedTiers.isEmpty())
		{
			recentlyPickedUp.clear();
			recentlyDropped.clear();
			return;
		}

		log.debug("Reconciling clue state after container {} changed; tiers={}, bankAuthoritative={}",
				containerId, changedTiers, bankContainer != null);

		for (ClueTier tier : changedTiers)
		{
			ClueCounts inventory = inventoryCounts.get(tier);
			ClueCounts bank = bankCounts.get(tier);

			boolean clueEnteredInv = inventory.hasClueScroll() && !previousInventoryClueScrollState.getOrDefault(tier, false);
			boolean clueLeftInv = !inventory.hasClueScroll() && previousInventoryClueScrollState.getOrDefault(tier, false);
			boolean challengeEnteredInv = inventory.hasChallengeScroll() && !previousInventoryChallengeScrollState.getOrDefault(tier, false);
			boolean challengeLeftInv = !inventory.hasChallengeScroll() && previousInventoryChallengeScrollState.getOrDefault(tier, false);
			boolean scrollBoxEnteredInv = inventory.scrollBoxCount() > previousInventoryScrollBoxCount.getOrDefault(tier, 0);
			boolean scrollBoxLeftInv = inventory.scrollBoxCount() < previousInventoryScrollBoxCount.getOrDefault(tier, 0);

			boolean bankedClueScroll = previousBankClueScrollState.getOrDefault(tier, false);
			boolean bankedChallengeScroll = previousBankChallengeScrollState.getOrDefault(tier, false);
			int assumedBankedScrollBoxCount = previousBankScrollBoxCount.getOrDefault(tier, 0);

			int count = inventory.scrollBoxCount();
			if (inventory.hasClueScroll())
				count++;
			if (inventory.hasChallengeScroll())
				count++;

			if (bankContainer != null) {
				bankedClueScroll = bank.hasClueScroll();
				bankedChallengeScroll = bank.hasChallengeScroll();
				assumedBankedScrollBoxCount = bank.scrollBoxCount();

				int bankCount = assumedBankedScrollBoxCount;
				bankCount += bankedClueScroll ? 1 : 0;
				bankCount += bankedChallengeScroll ? 1 : 0;

				if (bankedChallengeScroll && bankedClueScroll)
					bankCount -= 1;

				updateBankScrollFlag(tier, bankedChallengeScroll || bankedClueScroll,
						"authoritative bank container reconciliation");
				updateBankCount(tier, bankCount, "authoritative bank container reconciliation");
				// TODO: handle the case of depositing/withdrawing a clue item and picking up/dropping a clue item in the same tick
			} else if (bankWasOpenLastTick || depositBoxIsOpen || depositBoxWasOpenLastTick) {
				int currentCount = inventory.scrollBoxCount();
				int previousCount = previousInventoryScrollBoxCount.getOrDefault(tier, 0);
				int delta = previousCount - currentCount;

				if(!recentlyPickedUp.isEmpty() || !recentlyDropped.isEmpty()) {

					int pickedUp = recentlyPickedUp.getOrDefault(tier, 0);
					int dropped = recentlyDropped.getOrDefault(tier, 0);

					delta = delta - pickedUp + dropped;

					assumedBankedScrollBoxCount += delta;
				} else {
					assumedBankedScrollBoxCount += delta;

					if (clueEnteredInv) {
						bankedClueScroll = false;
					} else if (clueLeftInv) {
						bankedClueScroll = true;
					}
					if (challengeEnteredInv) {
						bankedChallengeScroll = false;
					} else if (challengeLeftInv) {
						bankedChallengeScroll = true;
					}

					updateBankScrollFlag(tier, bankedChallengeScroll || bankedClueScroll,
							"bank/deposit inventory delta reconciliation");

					int assumedBankCount = assumedBankedScrollBoxCount;
					if (bankedChallengeScroll || bankedClueScroll)
						assumedBankCount += 1;

					updateBankCount(tier, assumedBankCount,
							"bank/deposit inventory delta reconciliation");
				}
			}

			boolean hasScrollInBank = bankScrollFlags.getOrDefault(tier, false);

			count += clueCountStorage.getBankCount(tier);

			if ((inventory.hasClueScroll() && inventory.hasChallengeScroll())
				|| (inventory.hasClueScroll() && bankedChallengeScroll)
				|| (inventory.hasChallengeScroll() && bankedClueScroll)
				|| ((inventory.hasClueScroll() || inventory.hasChallengeScroll()) && hasScrollInBank)) {
				count -= 1;
				//log.info("inventory.hasClueScroll: {}, inventory.hasChallengeScroll: {}", inventory.hasClueScroll(), inventory.hasChallengeScroll());
				//log.info("bankedClueScroll: {}, bankedChallengeScroll: {}, hasScrollInBank: {}", bankedClueScroll, bankedChallengeScroll, hasScrollInBank);
			}
			updateTotalCount(tier, count, "clue container reconciliation");

			int cap = StackLimitCalculator.getStackLimit(tier, client);

			if (config.showFullStackInfobox())
				checkAndDisplayInfobox(tier, count, cap);

			int previousTotalClueCount = previousTotalClueCounts.getOrDefault(tier, 0);
			if (config.showChatMessage()) {
				if (scrollBoxEnteredInv
						&& (clueCounter.getClueCounts(tier) != previousTotalClueCount)
						&& previousTotalClueCounts.containsKey(tier)
						&& bankContainer == null
						&& !bankWasOpenLastTick
						&& !depositBoxIsOpen
						&& !depositBoxWasOpenLastTick) {

					String color = (count == cap) ? "ff0000" : "006600"; // red : green
					String message = String.format("<col=%s>Current %s clue count: %d/%d", color, tier.name().toLowerCase(), count, cap);
					client.addChatMessage(ChatMessageType.GAMEMESSAGE, "", message, null);
				}
			}

			previousBankScrollBoxCount.put(tier, assumedBankedScrollBoxCount);
			previousBankClueScrollState.put(tier, bankedClueScroll);
			previousBankChallengeScrollState.put(tier, bankedChallengeScroll);
			previousInventoryScrollBoxCount.put(tier, inventory.scrollBoxCount());
			previousInventoryClueScrollState.put(tier, inventory.hasClueScroll());
			previousInventoryChallengeScrollState.put(tier, inventory.hasChallengeScroll());
			previousTotalClueCounts.put(tier, clueCountStorage.getCount(tier));
		}
		inventorySnapshotInitialized = true;
		if (bankContainer != null)
		{
			bankSnapshotInitialized = true;
		}
		recentlyPickedUp.clear();
		recentlyDropped.clear();
	}

	private void applyToaBankResult(ToaBankResult result)
	{
		log.debug("Applying ToA tracker result: eliteScrollBoxes={}, eliteClueScroll={}, source='{}'",
				result.getEliteScrollBoxCount(), result.hasEliteClueScroll(), result.getConfirmationSource());
		applyToaEliteBankedRewards(
				result.getEliteScrollBoxCount(),
				result.hasEliteClueScroll(),
				result.getConfirmationSource()
		);
	}

	private void applyToaEliteBankedRewards(int bankedEliteScrollBoxCount, boolean bankedEliteClueScroll,
			String confirmationSource)
	{
		boolean bankScrollAlreadyRepresented = previousBankClueScrollState.getOrDefault(ClueTier.ELITE, false)
				|| bankScrollFlags.getOrDefault(ClueTier.ELITE, false);
		int bankedEliteClueIncrement = bankedEliteClueScroll && !bankScrollAlreadyRepresented ? 1 : 0;
		int totalBankCountIncrement = bankedEliteScrollBoxCount + bankedEliteClueIncrement;
		log.debug("Applying ToA elite bank result from '{}': scrollBoxes={}, clueScroll={}, bankScrollAlreadyRepresented={}, clueIncrement={}, totalIncrement={}",
				confirmationSource, bankedEliteScrollBoxCount, bankedEliteClueScroll,
				bankScrollAlreadyRepresented, bankedEliteClueIncrement, totalBankCountIncrement);

		if (totalBankCountIncrement > 0)
		{
			int updatedBankCount = clueCountStorage.getBankCount(ClueTier.ELITE) + totalBankCountIncrement;
			updateBankCount(ClueTier.ELITE, updatedBankCount, "ToA Bank-all: " + confirmationSource);

			int updatedTotalCount = clueCountStorage.getCount(ClueTier.ELITE) + totalBankCountIncrement;
			updateTotalCount(ClueTier.ELITE, updatedTotalCount, "ToA Bank-all: " + confirmationSource);
			previousTotalClueCounts.put(ClueTier.ELITE, updatedTotalCount);
			int eliteCap = StackLimitCalculator.getStackLimit(ClueTier.ELITE, client);
			if (config.showFullStackInfobox())
			{
				checkAndDisplayInfobox(ClueTier.ELITE, updatedTotalCount, eliteCap);
			}

			int updatedBankScrollBoxCount = previousBankScrollBoxCount.getOrDefault(ClueTier.ELITE, 0)
					+ bankedEliteScrollBoxCount;
			previousBankScrollBoxCount.put(ClueTier.ELITE, updatedBankScrollBoxCount);
			log.debug("Applied ToA elite deposit from '{}': scrollBoxes={}, clueIncrement={}, bankCount={}, totalCount={}, cachedBoxCount={}",
					confirmationSource, bankedEliteScrollBoxCount, bankedEliteClueIncrement,
					updatedBankCount, updatedTotalCount, updatedBankScrollBoxCount);
		}
		else
		{
			log.debug("ToA Bank-all result from '{}' produced no new elite bank-count increment", confirmationSource);
		}

		if (bankedEliteClueScroll)
		{
			previousBankClueScrollState.put(ClueTier.ELITE, true);
			updateBankScrollFlag(ClueTier.ELITE, true, "ToA Bank-all: " + confirmationSource);
			log.debug("Recorded ToA elite clue scroll in bank state from '{}'; countIncremented={}",
					confirmationSource, bankedEliteClueIncrement == 1);
		}
	}

	@Subscribe
	public void onItemSpawned(ItemSpawned event)
	{
		if (bankWasOpenLastTick || depositBoxIsOpen || depositBoxWasOpenLastTick)
		{
			int itemId = event.getItem().getId();
			ClueTier tier = ClueUtils.getClueTier(client, itemId);
			if (tier == null) return;

			recentlyDropped.put(tier, event.getItem().getQuantity());
		}
	}

	@Subscribe
	public void onItemDespawned(ItemDespawned event)
	{
		if (bankWasOpenLastTick || depositBoxIsOpen || depositBoxWasOpenLastTick)
		{
			int itemId = event.getItem().getId();
			ClueTier tier = ClueUtils.getClueTier(client, itemId);
			if (tier == null) return;

			recentlyPickedUp.put(tier, event.getItem().getQuantity());
		}
	}

	@Subscribe
	public void onMenuEntryAdded(MenuEntryAdded event)
	{
		if (!config.showInventoryRightClickOption()) return;

		if (event.getOption().equals("Inventory"))
		{
			client.getMenu().createMenuEntry(1)
					.setOption("View clue counts")
					.setType(MenuAction.RUNELITE)
					.onClick(e -> sendTotalClueCountsChatMessage())
					.setDeprioritized(true);
		}
	}


	@Provides
	ScrollBoxInfoConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(ScrollBoxInfoConfig.class);
	}
}
