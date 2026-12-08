package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.run.service.RunStreamProtocol.ParsedCursor;
import org.junit.jupiter.api.Test;

class RunStreamProtocolTest {

    @Test
    void keysUseRunIdHashTagForClusterSlotLocality() {
        assertThat(RunStreamProtocol.streamKey("run_123")).isEqualTo("athena:run:{run_123}:stream");
        assertThat(RunStreamProtocol.metaKey("run_123")).isEqualTo("athena:run:{run_123}:stream-meta");
        assertThat(RunStreamProtocol.epochKey("run_123")).isEqualTo("athena:run:{run_123}:stream-epoch");
    }

    @Test
    void formatsAndParsesVersionedOpaqueCursors() {
        String cursor = RunStreamProtocol.formatCursor("strminst_abc", "1733673600000-12");
        assertThat(cursor).isEqualTo("v1:strminst_abc:1733673600000-12");

        ParsedCursor parsed = RunStreamProtocol.parseCursor("  " + cursor + " ").orElseThrow();
        assertThat(parsed.instanceId()).isEqualTo("strminst_abc");
        assertThat(parsed.redisStreamId()).isEqualTo("1733673600000-12");

        assertThat(RunStreamProtocol.parseCursor(null)).isEmpty();
        assertThat(RunStreamProtocol.parseCursor("")).isEmpty();
        assertThat(RunStreamProtocol.parseCursor("5")).isEmpty();
        assertThat(RunStreamProtocol.parseCursor("v2:inst:1-0")).isEmpty();
        assertThat(RunStreamProtocol.parseCursor("v1::1-0")).isEmpty();
        assertThat(RunStreamProtocol.parseCursor("v1:inst:not-a-stream-id")).isEmpty();
        assertThat(RunStreamProtocol.parseCursor("v1:inst:1-0:extra")).isEmpty();
    }

    @Test
    void compares64BitStreamIdsWithoutNumberOverflow() {
        assertThat(RunStreamProtocol.compareStreamIds("1000-0", "1000-1")).isNegative();
        assertThat(RunStreamProtocol.compareStreamIds("1000-2", "1000-10")).isNegative();
        assertThat(RunStreamProtocol.compareStreamIds("1001-0", "1000-999")).isPositive();
        assertThat(RunStreamProtocol.compareStreamIds("9007199254740993-1", "9007199254740993-2"))
                .isNegative();
        assertThat(RunStreamProtocol.compareStreamIds("100-5", "100-5")).isZero();
        assertThatThrownBy(() -> RunStreamProtocol.compareStreamIds("bad", "100-0"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
