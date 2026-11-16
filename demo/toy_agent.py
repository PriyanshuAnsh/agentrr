#!/usr/bin/env python3
"""A ~100-line coding agent used by the agentrr demo.

Talks to the Anthropic Messages API over raw HTTP (streaming SSE) via ANTHROPIC_BASE_URL,
and gives the model three tools: write_file, read_file, list_files. Stdlib only.
"""
import json
import os
import sys
import urllib.request

BASE = os.environ.get("ANTHROPIC_BASE_URL", "https://api.anthropic.com").rstrip("/")
KEY = os.environ.get("ANTHROPIC_API_KEY", "demo")
MODEL = os.environ.get("TOY_MODEL", "claude-opus-5-5")

TOOLS = [
    {"name": "write_file", "description": "Write a UTF-8 file, replacing it.",
     "input_schema": {"type": "object", "properties": {"path": {"type": "string"}, "content": {"type": "string"}},
                      "required": ["path", "content"], "additionalProperties": False}},
    {"name": "read_file", "description": "Read a UTF-8 file.",
     "input_schema": {"type": "object", "properties": {"path": {"type": "string"}},
                      "required": ["path"], "additionalProperties": False}},
    {"name": "list_files", "description": "List files in the working directory.",
     "input_schema": {"type": "object", "properties": {}, "additionalProperties": False}},
]


def call(messages):
    body = json.dumps({"model": MODEL, "max_tokens": 16000, "stream": True, "tools": TOOLS,
                       "system": "You are a careful coding agent. Work in the current directory.",
                       "messages": messages}).encode()
    req = urllib.request.Request(BASE + "/v1/messages", data=body, method="POST", headers={
        "content-type": "application/json", "x-api-key": KEY, "anthropic-version": "2023-06-01"})
    blocks, stop = {}, None
    with urllib.request.urlopen(req) as resp:
        for raw in resp:
            line = raw.decode().strip()
            if not line.startswith("data:"):
                continue
            ev = json.loads(line[5:])
            t = ev["type"]
            if t == "content_block_start":
                cb = dict(ev["content_block"])
                if cb["type"] == "tool_use":
                    cb["_json"] = ""
                blocks[ev["index"]] = cb
            elif t == "content_block_delta":
                d, b = ev["delta"], blocks[ev["index"]]
                if d["type"] == "text_delta":
                    b["text"] += d["text"]
                    sys.stdout.write(d["text"])
                    sys.stdout.flush()
                elif d["type"] == "input_json_delta":
                    b["_json"] += d["partial_json"]
            elif t == "message_delta":
                stop = ev["delta"].get("stop_reason")
    content = []
    for i in sorted(blocks):
        b = blocks[i]
        if b["type"] == "tool_use":
            b["input"] = json.loads(b.pop("_json") or "{}")
        content.append(b)
    print()
    return content, stop


def run_tool(name, args):
    if name == "write_file":
        path = args["path"]
        os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
        with open(path, "w") as f:
            f.write(args["content"])
        return f"wrote {len(args['content'])} bytes to {path}"
    if name == "read_file":
        with open(args["path"]) as f:
            return f.read()
    if name == "list_files":
        return "\n".join(sorted(p for p in os.listdir(".") if not p.startswith(".")))
    raise ValueError(f"unknown tool {name}")


def main():
    task = " ".join(sys.argv[1:]) or "Build a small statistics module with tests."
    messages = [{"role": "user", "content": task}]
    for _ in range(25):
        content, stop = call(messages)
        messages.append({"role": "assistant", "content": content})
        if stop != "tool_use":
            return 0
        results = []
        for b in content:
            if b["type"] != "tool_use":
                continue
            print(f"  ⚙ {b['name']}({json.dumps(b['input'])[:60]}...)")
            try:
                out, err = run_tool(b["name"], b["input"]), False
            except Exception as e:  # report tool failures to the model
                out, err = str(e), True
            results.append({"type": "tool_result", "tool_use_id": b["id"], "content": out, "is_error": err})
        messages.append({"role": "user", "content": results})
    print("turn limit reached", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
