package dev.agentrr.core;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class RunMeta {
    public String id;
    public String name;
    /** "record" or "replay". */
    public String mode;
    public String sourceRun;
    public String createdAt;
    public String endedAt;
    public List<String> command;
    public String workspace;
    public Integer exitCode;
    public String initialSnapshot;
    public String finalSnapshot;
    public Map<String, String> upstreams = new LinkedHashMap<>();
    public Map<String, Integer> replayStats;
    public String version;

    public String label() {
        return name != null ? id + " (" + name + ")" : id;
    }
}
