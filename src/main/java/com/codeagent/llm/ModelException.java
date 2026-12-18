package com.codeagent.llm;

import com.codeagent.error.ErrorCode;

/** 携带统一错误码的模型调用异常。 */
public class ModelException extends Exception {
    private final ErrorCode code;

    public ModelException(ErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }
}
