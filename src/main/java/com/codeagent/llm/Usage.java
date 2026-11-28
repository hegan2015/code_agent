package com.codeagent.llm;

/** API 返回的真实用量。金额只用它折算，不用估算值（红线 15/16）。 */
public class Usage {
    public int promptTokens;
    public int completionTokens;
    public int cacheHitTokens;
    public int cacheMissTokens;
    /** true = 来自 API 实测；false = 本地 stub 的确定性计数，展示时必须标注来源。 */
    public boolean measured;

    public Usage() {
    }

    public Usage(int prompt, int completion, int cacheHit, int cacheMiss, boolean measured) {
        this.promptTokens = prompt;
        this.completionTokens = completion;
        this.cacheHitTokens = cacheHit;
        this.cacheMissTokens = cacheMiss;
        this.measured = measured;
    }

    public int total() {
        return promptTokens + completionTokens;
    }
}