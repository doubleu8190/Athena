package com.athena.eval.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.entity.SnapshotArtifactItem;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;

public class SnapshotArtifactListTypeHandler extends JsonbTypeHandler<List<SnapshotArtifactItem>> {

    public SnapshotArtifactListTypeHandler() {
        super(new TypeReference<List<SnapshotArtifactItem>>() {
        });
    }
}
