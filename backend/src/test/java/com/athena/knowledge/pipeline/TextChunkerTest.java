package com.athena.knowledge.pipeline;

import com.athena.knowledge.enums.TextBlockKind;
import com.athena.knowledge.enums.ChunkLocatorKind;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.TextBlock;
import com.athena.knowledge.pipeline.TextChunker.ChunkPiece;
import com.athena.llm.client.TokenCounter;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class TextChunkerTest {

    private final TextChunker chunker = new TextChunker(new TokenCounter());

    @Test
    void chunk_handlesNullEmptyAndBlankBlocks() {
        assertThat(chunker.chunk(null)).isEmpty();
        assertThat(chunker.chunk(List.of())).isEmpty();
        List<TextBlock> blanks = new ArrayList<>();
        blanks.add(null);
        blanks.add(new TextBlock(null, new ChunkLocator(ChunkLocatorKind.TEXT)));
        blanks.add(new TextBlock("   \n\t ", new ChunkLocator(ChunkLocatorKind.TEXT)));
        assertThat(chunker.chunk(blanks)).isEmpty();
    }

    @Test
    void chunk_mergesSameRegionShortBlocksAndSplitsAcrossDifferentRegions() {
        ChunkLocator loc1 = new ChunkLocator(ChunkLocatorKind.PDF, 1, 1, 2, "Intro", null, null, null, "s1", null);
        ChunkLocator loc2 = new ChunkLocator(ChunkLocatorKind.PDF, 1, 3, 5, "Intro", null, null, null, "s2", null);
        ChunkLocator loc3 = new ChunkLocator(ChunkLocatorKind.PDF, 2, 1, 2, "Intro", null, null, null, "s3", null);

        List<ChunkPiece> pieces = chunker.chunk(List.of(
                new TextBlock("First paragraph.", loc1),
                new TextBlock("Second paragraph.", loc2),
                new TextBlock("Next page paragraph.", loc3)));

        assertThat(pieces).hasSize(2);
        assertThat(pieces.get(0).content()).isEqualTo("First paragraph.\nSecond paragraph.");
        assertThat(pieces.get(0).locator().startLine()).isEqualTo(1);
        assertThat(pieces.get(0).locator().endLine()).isEqualTo(5);
        assertThat(pieces.get(0).locator().shape()).isEqualTo("s1-s2");
        assertThat(pieces.get(1).content()).isEqualTo("Next page paragraph.");
        assertThat(pieces.get(1).locator().page()).isEqualTo(2);
    }

    @Test
    void chunk_isolatesCodeBlocksAndSplitsOversizedCode() {
        ChunkLocator textLoc = new ChunkLocator(ChunkLocatorKind.MD, null, 1, 1, "Sec", null, null, null, null, null);
        ChunkLocator codeLoc = new ChunkLocator(ChunkLocatorKind.MD, null, 2, 10, "Sec", null, null, null, null, null);
        String longCode = "int x = 123456789;\n".repeat(200);

        List<ChunkPiece> pieces = chunker.chunk(List.of(
                new TextBlock("Before code", textLoc),
                new TextBlock("short code()", codeLoc, TextBlockKind.CODE),
                new TextBlock(longCode, codeLoc, TextBlockKind.CODE),
                new TextBlock("After code", textLoc)));

        assertThat(pieces.get(0).content()).isEqualTo("Before code");
        assertThat(pieces.get(1).content()).isEqualTo("short code()");
        assertThat(pieces.size()).isGreaterThan(3);
        assertThat(pieces.get(pieces.size() - 1).content()).isEqualTo("After code");
    }

    @Test
    void chunk_mergesTableRowsRepeatsHeaderOnOverflowAndMergesCellRanges() {
        ChunkLocator hLoc = new ChunkLocator(ChunkLocatorKind.XLSX, null, 1, 1, null, "Sheet1", "A1:C1", null, null, null);
        ChunkLocator r1Loc = new ChunkLocator(ChunkLocatorKind.XLSX, null, 2, 2, null, "Sheet1", "A2:C2", null, null, null);
        ChunkLocator r2Loc = new ChunkLocator(ChunkLocatorKind.XLSX, null, 3, 3, null, "Sheet1", "A3:C3", null, null, null);

        String header = "ColA | ColB | ColC";
        String bigRow = "val_" + "data ".repeat(550);

        List<ChunkPiece> pieces = chunker.chunk(List.of(
                new TextBlock("Preamble text", new ChunkLocator(ChunkLocatorKind.MD)),
                new TextBlock(header, hLoc, TextBlockKind.TABLE_ROW),
                new TextBlock("1 | 2 | 3", r1Loc, TextBlockKind.TABLE_ROW),
                new TextBlock(bigRow, r2Loc, TextBlockKind.TABLE_ROW),
                new TextBlock(bigRow, r2Loc, TextBlockKind.TABLE_ROW)));

        assertThat(pieces.get(0).content()).isEqualTo("Preamble text");
        assertThat(pieces.get(1).content()).contains(header).contains("1 | 2 | 3");
        assertThat(pieces.get(1).locator().cellRange()).isEqualTo("A1:C2");
        assertThat(pieces.size()).isGreaterThanOrEqualTo(3);
        assertThat(pieces.get(2).content()).startsWith(header);
    }

    @Test
    void chunk_splitsLongProseOnParagraphSentenceClauseAndDecimalBoundaries() {
        // Use a deterministic character-length TokenCounter stub to exercise split paths
        TokenCounter charCounter = mock(TokenCounter.class);
        when(charCounter.countTokens(anyString()))
                .thenAnswer(inv -> ((String) inv.getArgument(0)).length());
        TextChunker charChunker = new TextChunker(charCounter);
        String para1 = "A".repeat(450) + "\n\n" + "B".repeat(450);
        String sentences = "Hello world 3.14 is pi. ".repeat(40);
        String clauses = "item_one, item_two, ".repeat(50);

        List<ChunkPiece> p1 = charChunker.chunk(List.of(new TextBlock(para1, new ChunkLocator(ChunkLocatorKind.TEXT))));
        assertThat(p1.size()).isGreaterThanOrEqualTo(2);

        List<ChunkPiece> p2 = charChunker.chunk(List.of(new TextBlock(sentences, new ChunkLocator(ChunkLocatorKind.TEXT))));
        assertThat(p2.size()).isGreaterThanOrEqualTo(2);

        List<ChunkPiece> p3 = charChunker.chunk(List.of(new TextBlock(clauses, new ChunkLocator(ChunkLocatorKind.TEXT))));
        assertThat(p3.size()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void buildIndexText_includesTitleValidHeadingSheetSlideAndIgnoresPlaceholders() {
        ChunkLocator full = new ChunkLocator(ChunkLocatorKind.PPTX, null, null, null, "Architecture", "Summary", null, 3, null, null);
        assertThat(TextChunker.buildIndexText("body", full, "Design Doc"))
                .isEqualTo("Design Doc | Architecture | Sheet: Summary | Slide 3\nbody");

        ChunkLocator ignoredHeading = new ChunkLocator(ChunkLocatorKind.DOCX, null, null, null, "Normal", null, null, null, null, null);
        assertThat(TextChunker.buildIndexText("body", ignoredHeading, null)).isEqualTo("body");

        ChunkLocator tablePlaceholder = new ChunkLocator(ChunkLocatorKind.DOCX, null, null, null, "Table 12", null, null, null, null, null);
        assertThat(TextChunker.buildIndexText("body", tablePlaceholder, "  ")).isEqualTo("body");
    }
}
