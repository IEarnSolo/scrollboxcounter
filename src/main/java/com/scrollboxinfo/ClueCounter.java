package com.scrollboxinfo;

import com.scrollboxinfo.data.ClueCountStorage;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.*;
import net.runelite.client.game.ItemManager;

import javax.inject.Inject;
import java.util.EnumMap;
import java.util.Map;

@Slf4j
public class ClueCounter
{
    private final Client client;
    private final ClueCountStorage storage;
    private final ItemManager itemManager;

    @Inject
    public ClueCounter(Client client, ClueCountStorage storage, ItemManager itemManager)
    {
        this.client = client;
        this.storage = storage;
        this.itemManager = itemManager;
    }

    public int getClueCounts(ClueTier tier)
    {
        return storage.getCount(tier);
    }

    public ClueCounts getClueCounts(ClueTier tier, ItemContainer container)
    {
        return getClueCounts(container).get(tier);
    }

    public Map<ClueTier, ClueCounts> getClueCounts(ItemContainer container)
    {
        EnumMap<ClueTier, Integer> scrollBoxCounts = new EnumMap<>(ClueTier.class);
        EnumMap<ClueTier, Boolean> clueScrolls = new EnumMap<>(ClueTier.class);
        EnumMap<ClueTier, Boolean> challengeScrolls = new EnumMap<>(ClueTier.class);

        for (ClueTier tier : ClueTier.values())
        {
            scrollBoxCounts.put(tier, 0);
            clueScrolls.put(tier, false);
            challengeScrolls.put(tier, false);
        }

        if (container != null)
        {
            for (Item item : container.getItems())
            {
                if (item == null || item.getId() <= 0)
                    continue;

                ClueTier itemTier = ClueUtils.getClueTier(client, item.getId());
                if (itemTier == null)
                    continue;

                ItemComposition itemDef = client.getItemDefinition(item.getId());
                if (itemDef == null)
                    continue;

                String name = itemDef.getName().toLowerCase();

                if (name.startsWith("scroll box ("))
                {
                    scrollBoxCounts.merge(itemTier, item.getQuantity(), Integer::sum);
                }
                else if (name.startsWith("clue scroll ("))
                {
                    clueScrolls.put(itemTier, true);
                }
                else if (name.startsWith("challenge scroll ("))
                {
                    challengeScrolls.put(itemTier, true);
                }
            }
        }

        EnumMap<ClueTier, ClueCounts> counts = new EnumMap<>(ClueTier.class);
        for (ClueTier tier : ClueTier.values())
        {
            counts.put(tier, new ClueCounts(
                    scrollBoxCounts.get(tier),
                    clueScrolls.get(tier),
                    challengeScrolls.get(tier)
            ));
        }
        return counts;
    }
}
