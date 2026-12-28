package com.athena.conversation.context;

import java.util.List;

@FunctionalInterface
public interface EpisodeSummarizer {

    String summarize(List<CanonicalHistoryEntry> entries);

    EpisodeSummarizer DETERMINISTIC =
            entries -> {
                StringBuilder sb = new StringBuilder();
                for (CanonicalHistoryEntry entry : entries) {
                    if (!sb.isEmpty()) {
                        sb.append('\n');
                    }
                    String text = entry.content() == null ? "" : entry.content().replaceAll("\\s+", " ").trim();
                    if (text.length() > 160) {
                        text = text.substring(0, 160) + "...";
                    }
                    sb.append('[')
                            .append(entry.seq())
                            .append(' ')
                            .append(entry.role())
                            .append("] ")
                            .append(text);
                }
                return sb.toString();
            };
}
