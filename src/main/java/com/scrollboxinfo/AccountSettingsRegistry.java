package com.scrollboxinfo;

import java.awt.Color;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

final class AccountSettingsRegistry
{
	private static final List<AccountSetting<?>> VISIBLE_SETTINGS = Collections.unmodifiableList(Arrays.asList(
			setting("showBanked", Boolean.class, ScrollBoxInfoConfig::showBanked, true),
			setting("showCurrent", Boolean.class, ScrollBoxInfoConfig::showCurrent, true),
			setting("showCap", Boolean.class, ScrollBoxInfoConfig::showCap, true),
			setting("showNextUnlock", Boolean.class, ScrollBoxInfoConfig::showNextUnlock, true),
			setting("showNextUnlockOnCaskets", Boolean.class, ScrollBoxInfoConfig::showNextUnlockOnCaskets, true),
			setting("showClueRewardUnlocks", Boolean.class, ScrollBoxInfoConfig::showClueRewardUnlocks, true),
			setting("markFullStack", Boolean.class, ScrollBoxInfoConfig::markFullStack, true),
			setting("showTierLabel", Boolean.class, ScrollBoxInfoConfig::showTierLabel, true),
			setting("useTierShortnames", Boolean.class, ScrollBoxInfoConfig::useTierShortnames, true),
			setting("colorTierLabel", Boolean.class, ScrollBoxInfoConfig::colorTierLabel, true),
			setting("beginnerTierColor", Color.class, ScrollBoxInfoConfig::beginnerTierColor, true),
			setting("easyTierColor", Color.class, ScrollBoxInfoConfig::easyTierColor, true),
			setting("mediumTierColor", Color.class, ScrollBoxInfoConfig::mediumTierColor, true),
			setting("hardTierColor", Color.class, ScrollBoxInfoConfig::hardTierColor, true),
			setting("eliteTierColor", Color.class, ScrollBoxInfoConfig::eliteTierColor, true),
			setting("masterTierColor", Color.class, ScrollBoxInfoConfig::masterTierColor, true),
			setting("showBankedPosition", ScrollBoxInfoConfig.TextPosition.class, ScrollBoxInfoConfig::showBankedPosition, true),
			setting("showCurrentTotalPosition", ScrollBoxInfoConfig.TextPosition.class, ScrollBoxInfoConfig::showCurrentTotalPosition, true),
			setting("showStackLimitPosition", ScrollBoxInfoConfig.TextPosition.class, ScrollBoxInfoConfig::showStackLimitPosition, true),
			setting("showClueScrollOverlay", ScrollBoxInfoConfig.ClueScrollOverlay.class, ScrollBoxInfoConfig::showClueScrollOverlay, true),
			setting("showFullStackInfobox", Boolean.class, ScrollBoxInfoConfig::showFullStackInfobox, true),
			setting("showBeginnerInfobox", Boolean.class, ScrollBoxInfoConfig::showBeginnerInfobox, true),
			setting("showEasyInfobox", Boolean.class, ScrollBoxInfoConfig::showEasyInfobox, true),
			setting("showMediumInfobox", Boolean.class, ScrollBoxInfoConfig::showMediumInfobox, true),
			setting("showHardInfobox", Boolean.class, ScrollBoxInfoConfig::showHardInfobox, true),
			setting("showEliteInfobox", Boolean.class, ScrollBoxInfoConfig::showEliteInfobox, true),
			setting("showMasterInfobox", Boolean.class, ScrollBoxInfoConfig::showMasterInfobox, true),
			setting("showChatMessage", Boolean.class, ScrollBoxInfoConfig::showChatMessage, true),
			setting("showInventoryRightClickOption", Boolean.class, ScrollBoxInfoConfig::showInventoryRightClickOption, true),
			setting("saveSettingsToOsrsAccount", Boolean.class, ScrollBoxInfoConfig::saveSettingsToOsrsAccount, false)
	));
	private static final List<AccountSetting<?>> SNAPSHOT_SETTINGS;
	private static final Map<String, AccountSetting<?>> SETTINGS_BY_KEY;

	static
	{
		List<AccountSetting<?>> snapshotSettings = new ArrayList<>();
		Map<String, AccountSetting<?>> settingsByKey = new HashMap<>();
		for (AccountSetting<?> setting : VISIBLE_SETTINGS)
		{
			AccountSetting<?> previous = settingsByKey.put(setting.getKey(), setting);
			if (previous != null)
			{
				throw new IllegalStateException("Duplicate account-setting registry key: " + setting.getKey());
			}

			if (setting.isIncludedInSnapshot())
			{
				snapshotSettings.add(setting);
			}
		}

		SNAPSHOT_SETTINGS = Collections.unmodifiableList(snapshotSettings);
		SETTINGS_BY_KEY = Collections.unmodifiableMap(settingsByKey);
	}

	private AccountSettingsRegistry()
	{
	}

	private static <T> AccountSetting<T> setting(
			String key,
			Class<T> type,
			Function<ScrollBoxInfoConfig, T> getter,
			boolean includedInSnapshot)
	{
		return new AccountSetting<>(key, type, getter, includedInSnapshot);
	}

	static List<AccountSetting<?>> getSnapshotSettings()
	{
		return SNAPSHOT_SETTINGS;
	}

	static List<AccountSetting<?>> getVisibleSettings()
	{
		return VISIBLE_SETTINGS;
	}

	static AccountSetting<?> getByKey(String key)
	{
		return SETTINGS_BY_KEY.get(key);
	}
}
