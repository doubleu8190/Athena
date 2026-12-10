package com.athena.eval.typehandler;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.model.GraderEvidence;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * 评测评分明细 evidence_json 字段的强类型 JSONB TypeHandler。
 */
public class GraderEvidenceTypeHandler extends JsonbTypeHandler<GraderEvidence> {

    public GraderEvidenceTypeHandler() {
        super(new TypeReference<>() {});
    }
}
