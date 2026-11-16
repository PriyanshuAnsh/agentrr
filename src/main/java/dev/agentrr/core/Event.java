package dev.agentrr.core;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * One captured HTTP exchange between the agent and the model provider.
 * Bodies are stored by hash in the {@link ObjectStore}; the event itself is one line of
 * {@code events.jsonl}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Event {
    public int seq;
    /** Milliseconds since run start when the request arrived. */
    public long t;
    public long durationMs;
    /** "llm" for model-turn endpoints, "aux" for everything else (count_tokens, models, ...). */
    public String kind;
    public String provider;
    public String method;
    public String path;
    public Map<String, String> reqHeaders;
    public String reqBody;
    public String matchKey;
    public int status;
    public Map<String, String> respHeaders;
    public String respBody;
    public boolean streaming;
    /** [offsetMs-from-request-start, byteLength] for each chunk as it arrived upstream. */
    public List<long[]> chunks = new ArrayList<>();
    /** Workspace tree hash captured when the request arrived (state the model was reacting to). */
    public String snapshot;
    public String error;
    /** Replay runs only: "exact", "fuzzy", "live", "miss". */
    public String replay;
    /** Replay runs only: seq of the recorded event that was served. */
    public Integer sourceSeq;

    public boolean isLlm() {
        return "llm".equals(kind);
    }
}
