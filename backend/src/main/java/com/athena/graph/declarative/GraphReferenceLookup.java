package com.athena.graph.declarative;

import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;
import java.util.Optional;
import java.util.Set;

public interface GraphReferenceLookup {

    record SubgraphRefInfo(
            String graphId,
            String versionId,
            GraphVersionStatus status,
            GraphSpec spec) {
    }

    boolean modelProfileExists(String modelProfileId);

    boolean promptVersionExists(String promptVersionId);

    boolean toolPatternMatchesAny(String toolPattern);

    Optional<SubgraphRefInfo> findSubgraphByVersionId(String graphVersionId);

    Optional<SubgraphRefInfo> findLatestPublishedSubgraphBySlug(String slug);

    Set<String> identityBoundParams();

    static GraphReferenceLookup permissive() {
        return new GraphReferenceLookup() {
            @Override
            public boolean modelProfileExists(String modelProfileId) {
                return true;
            }

            @Override
            public boolean promptVersionExists(String promptVersionId) {
                return true;
            }

            @Override
            public boolean toolPatternMatchesAny(String toolPattern) {
                return true;
            }

            @Override
            public Optional<SubgraphRefInfo> findSubgraphByVersionId(String graphVersionId) {
                return Optional.empty();
            }

            @Override
            public Optional<SubgraphRefInfo> findLatestPublishedSubgraphBySlug(String slug) {
                return Optional.empty();
            }

            @Override
            public Set<String> identityBoundParams() {
                return Set.of("operator_id", "auditor_no", "applicant_no", "user_id");
            }
        };
    }
}
