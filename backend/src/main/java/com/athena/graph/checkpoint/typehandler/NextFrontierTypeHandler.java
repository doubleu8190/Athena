package com.athena.graph.checkpoint.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.graph.checkpoint.model.NextFrontier;

public class NextFrontierTypeHandler extends JsonbTypeHandler<NextFrontier> {

    public NextFrontierTypeHandler() {
        super(NextFrontier.class);
    }
}
