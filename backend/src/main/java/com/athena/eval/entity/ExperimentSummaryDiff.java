package com.athena.eval.entity;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record ExperimentSummaryDiff(
        @JsonProperty("control_variant_key") String controlVariantKey,
        @JsonProperty("variants") List<VariantDiffItem> variants) {

    public static final ExperimentSummaryDiff EMPTY = new ExperimentSummaryDiff(null, List.of());

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record VariantDiffItem(
            @JsonProperty("variant_key") String variantKey,
            @JsonProperty("pass_rate_delta") double passRateDelta,
            @JsonProperty("mean_score_delta") double meanScoreDelta,
            @JsonProperty("avg_supersteps_delta") double avgSuperstepsDelta,
            @JsonProperty("cost_delta_usd") String costDeltaUsd) {
    }
}
