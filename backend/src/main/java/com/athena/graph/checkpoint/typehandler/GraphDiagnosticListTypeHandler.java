package com.athena.graph.checkpoint.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.graph.declarative.GraphSpecModels.GraphDiagnostic;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;

public class GraphDiagnosticListTypeHandler extends JsonbTypeHandler<List<GraphDiagnostic>> {

    public GraphDiagnosticListTypeHandler() {
        super(new TypeReference<List<GraphDiagnostic>>() {
        });
    }
}
