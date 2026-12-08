package com.scrollboxinfo;

import java.util.function.Function;

final class AccountSetting<T>
{
	private final String key;
	private final Class<T> type;
	private final Function<ScrollBoxInfoConfig, T> getter;
	private final boolean includedInSnapshot;

	AccountSetting(
			String key,
			Class<T> type,
			Function<ScrollBoxInfoConfig, T> getter,
			boolean includedInSnapshot)
	{
		this.key = key;
		this.type = type;
		this.getter = getter;
		this.includedInSnapshot = includedInSnapshot;
	}

	String getKey()
	{
		return key;
	}

	Class<T> getType()
	{
		return type;
	}

	T getValue(ScrollBoxInfoConfig config)
	{
		return getter.apply(config);
	}

	boolean isIncludedInSnapshot()
	{
		return includedInSnapshot;
	}
}
