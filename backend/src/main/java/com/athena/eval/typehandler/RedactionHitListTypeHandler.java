package com.athena.eval.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.model.EvalModels.RedactionHit;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;

public class RedactionHitListTypeHandler extends JsonbTypeHandler<List<RedactionHit>> {

    public RedactionHitListTypeHandler() {
        super(new TypeReference<List<RedactionHit>>() {
        });
    }
}
