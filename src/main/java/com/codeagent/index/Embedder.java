package com.codeagent.index;

/** 文本向量化契约：同输入同输出（本地实现），维度由实现决定。 */
public interface Embedder {

    float[] embed(String text);

    String name();

    /** 向量维度；远程实现在首次成功调用前可能返回 0（未知）。 */
    int dim();
}