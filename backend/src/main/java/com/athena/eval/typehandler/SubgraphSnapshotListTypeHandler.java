package com.athena.eval.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.entity.SubgraphSnapshotItem;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;

public class SubgraphSnapshotListTypeHandler extends JsonbTypeHandler<List<SubgraphSnapshotItem>> {

    public SubgraphSnapshotListTypeHandler() {
        super(new TypeReference<List<SubgraphSnapshotItem>>() {
        });
    }
}
