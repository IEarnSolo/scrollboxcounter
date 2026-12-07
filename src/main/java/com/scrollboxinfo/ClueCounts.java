package com.scrollboxinfo;

import java.util.Objects;

public class ClueCounts {

    private final int scrollBoxCount;
    private final boolean hasClueScroll;
    private final boolean hasChallengeScroll;

    public ClueCounts(int scrollBoxCount, boolean hasClueScroll, boolean hasChallengeScroll) {
        this.scrollBoxCount = scrollBoxCount;
        this.hasClueScroll = hasClueScroll;
        this.hasChallengeScroll = hasChallengeScroll;
    }

    public int scrollBoxCount() {
        return scrollBoxCount;
    }

    public boolean hasClueScroll() {
        return hasClueScroll;
    }

    public boolean hasChallengeScroll() {
        return hasChallengeScroll;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ClueCounts)) {
            return false;
        }

        ClueCounts that = (ClueCounts) other;
        return scrollBoxCount == that.scrollBoxCount
                && hasClueScroll == that.hasClueScroll
                && hasChallengeScroll == that.hasChallengeScroll;
    }

    @Override
    public int hashCode() {
        return Objects.hash(scrollBoxCount, hasClueScroll, hasChallengeScroll);
    }

    @Override
    public String toString() {
        return "ClueCounts{" +
                "scrollBoxCount=" + scrollBoxCount +
                ", hasClueScroll=" + hasClueScroll +
                ", hasChallengeScroll=" + hasChallengeScroll +
                '}';
    }
}
