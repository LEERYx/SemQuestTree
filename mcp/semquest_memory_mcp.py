# -*- coding: utf-8 -*-
"""SemQuestTree 长期记忆 MCP server（stdio 传输，零依赖 Python 3.7+）。

把问义树服务包装成 AI 可用的长期记忆工具：memory_add / memory_add_batch 写入，
memory_quest 语义检索。决策判定由 SemQuestServer 完成，本进程只做协议桥接。

运行前提：SemQuestServer 已启动（默认 http://127.0.0.1:8787）。
    java -cp target/classes org.example.SemQuestServer

接入（MCP 客户端 mcpServers 配置，command 直跑本文件）：
    {"mcpServers": {"semquest-memory": {
        "command": "python3",
        "args": ["/Users/code/other/SemQuestTree/mcp/semquest_memory_mcp.py"],
        "env": {"SEMQUEST_TABLE": ""}}}}

环境变量：
    SEMQUEST_URL    服务地址，默认 http://127.0.0.1:8787
    SEMQUEST_TABLE  固定表 id（如 t-mxg3wil9）；未配置时自动使用/创建名为「长期记忆」的 noul 表
"""
import json
import os
import sys
import urllib.error
import urllib.request

BASE_URL = os.environ.get("SEMQUEST_URL", "http://127.0.0.1:8787").rstrip("/")
FIXED_TABLE = os.environ.get("SEMQUEST_TABLE", "").strip()
AUTO_TABLE_NAME = "长期记忆"

_resolved_table = None   # 自动建表只做一次，缓存表 id

# ── 记忆规范文案（写进工具描述，add / add_batch 共用）──────────────────
MEMO_RULE = (
    "⚠️ 这是长期记忆存储，不是对话缓存——不要什么都存。"
    "只存值得跨会话长期保留的事实性信息：用户的身份/偏好/习惯、项目的重要约定与结论、"
    "用户明确要求记住的事。不要存：寒暄闲聊、一次性任务的过程细节、临时状态、"
    "可从代码或文档直接查到的信息、与已有记忆重复或近似的内容（拿不准时先用 memory_quest 查重）。"
    "每条记忆的格式：一句话或一段话，主语放在开头，写成自包含的陈述句，脱离上下文也能读懂。"
    "例如：「用户是男性」「用户的 shell 是 zsh」「SemQuestTree 服务固定跑在 8787 端口」。"
)


def http_post(path, body, timeout=300):
    req = urllib.request.Request(
        BASE_URL + path,
        data=json.dumps(body, ensure_ascii=False).encode("utf-8"),
        headers={"Content-Type": "application/json; charset=utf-8"},
        method="POST")
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def http_get(path, timeout=30):
    with urllib.request.urlopen(urllib.request.Request(BASE_URL + path), timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def resolve_table(table_id=None):
    """定位表：参数指定 > 环境变量 > 自动使用/创建「长期记忆」表。"""
    global _resolved_table
    if table_id:
        return table_id
    if FIXED_TABLE:
        return FIXED_TABLE
    if _resolved_table:
        return _resolved_table
    try:
        tables = http_get("/api/tables")
    except Exception:
        raise RuntimeError("无法连接问义树服务 " + BASE_URL
                           + "，请先启动：java -cp target/classes org.example.SemQuestServer")
    for t in tables:
        if t.get("name") == AUTO_TABLE_NAME:
            _resolved_table = t["id"]
            return _resolved_table
    created = http_post("/api/tables",
                        {"name": AUTO_TABLE_NAME, "mode": "noul",
                         "note": "MCP 长期记忆（首次调用自动建表）"})
    _resolved_table = created["id"]
    return _resolved_table


def clip(text, limit=500):
    text = (text or "").strip()
    return text if len(text) <= limit else text[:limit] + "…"


def tool_memory_add(args):
    content = (args.get("content") or "").strip()
    if not content:
        return "未提供记忆内容（content 为空），什么也没存。", True
    body = {"content": content}
    if args.get("id"):
        body["id"] = args["id"]
    r = http_post("/api/t/%s/add" % resolve_table(), body)
    lines = ["已存入长期记忆（落位叶：%s）。" % "、".join(r.get("leaves") or [])]
    new_branches = []
    for gs in r.get("growthStep") or []:   # growthStep 是数组，每项才是步骤 dict
        if gs.get("kept"):
            new_branches += [b.get("name", "") for b in gs.get("branches") or []]
    if new_branches:
        lines.append("该记忆在库中找不到承接类目，已自动长出新分支：%s。" % "、".join(new_branches))
    return "\n".join(lines), False


def tool_memory_add_batch(args):
    docs = args.get("docs") or []
    if not docs:
        return "未提供记忆条目（docs 为空），什么也没存。", True
    r = http_post("/api/t/%s/addBatch" % resolve_table(), {"docs": docs})
    lines = ["批量存入：共 %d 条，成功 %d 条。" % (r.get("total", len(docs)), r.get("added", 0))]
    for res in r.get("results") or []:
        lines.append("· %s → %s" % (res.get("id") or "(自动 id)",
                                    "、".join(res.get("leaves") or [])))
    for f in r.get("failed") or []:
        lines.append("· 第 %d 条失败：%s" % (f.get("index", -1), f.get("error", "未知原因")))
    return "\n".join(lines), False


def tool_memory_quest(args):
    query = (args.get("query") or "").strip()
    if not query:
        return "未提供查询（query 为空）。", True
    r = http_post("/api/t/%s/quest" % resolve_table(), {"query": query, "confirm": False})
    if r.get("confirmRequired"):
        r = http_post("/api/t/%s/quest" % resolve_table(), {"query": query, "confirm": True})
    ranked = r.get("ranked") or []
    leaves = r.get("matchedLeaves") or []
    if not ranked:
        return "无命中记忆——长期记忆库里还没有与「%s」相关的内容。" % clip(query, 60), False
    lines = ["命中 %d 条记忆（命中类目：%s）：" % (len(ranked), "、".join(leaves))]
    for i, d in enumerate(ranked, 1):
        lines.append("%d. [score=%s] %s" % (i, d.get("score"), clip(d.get("content"), 400)))
    if r.get("catScopeDocs"):
        lines.append("（类目意图命中，已返回该类目全部 %s 条）" % r["catScopeDocs"])
    return "\n".join(lines), False


TOOLS = [
    {
        "name": "memory_quest",
        "description": "从问义树长期记忆库中语义检索过往记忆。需要历史上下文时调用：回答关于用户、"
                       "用户偏好、项目约定或此前聊过的话题的问题之前，先来这里查。查询写自然语言"
                       "（陈述句或关键词句均可），如「用户的 shell 是什么」「之前定过的提示词规范」。"
                       "返回按相关度排序的记忆条目。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "query": {"type": "string", "description": "检索句，自然语言"}}, 
            "required": ["query"],
        },
    },
    {
        "name": "memory_add",
        "description": "向问义树长期记忆库写入一条记忆。" + MEMO_RULE,
        "inputSchema": {
            "type": "object",
            "properties": {
                "content": {"type": "string", "description": "记忆正文，一句话或一段话，主语放开头"},
                "id": {"type": "string", "description": "可选记忆 id，同 id 重写=更新旧记忆"}},
            "required": ["content"],
        },
    },
    {
        "name": "memory_add_batch",
        "description": "向问义树长期记忆库批量写入多条记忆（单次最多 500 条），适合会话收尾时把"
                       "值得保留的几件事一次存齐。" + MEMO_RULE,
        "inputSchema": {
            "type": "object",
            "properties": {
                "docs": {"type": "array", "items": {
                    "type": "object",
                    "properties": {
                        "content": {"type": "string", "description": "记忆正文，主语放开头"},
                        "id": {"type": "string", "description": "可选记忆 id"}},
                    "required": ["content"]}}},
            "required": ["docs"],
        },
    },
]


def dispatch(name, args):
    if name == "memory_quest":
        return tool_memory_quest(args)
    if name == "memory_add":
        return tool_memory_add(args)
    if name == "memory_add_batch":
        return tool_memory_add_batch(args)
    raise KeyError(name)


def rpc_error(code, message, msg_id):
    return {"jsonrpc": "2.0", "id": msg_id, "error": {"code": code, "message": message}}


def handle(msg):
    method = msg.get("method", "")
    msg_id = msg.get("id")
    if method == "initialize":
        return {"jsonrpc": "2.0", "id": msg_id,
                "result": {"protocolVersion": (msg.get("params") or {}).get("protocolVersion")
                                           or "2024-11-05",
                           "capabilities": {"tools": {}},
                           "serverInfo": {"name": "semquest-memory", "version": "1.0.0"}}}
    if method == "ping":
        return {"jsonrpc": "2.0", "id": msg_id, "result": {}}
    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": msg_id, "result": {"tools": TOOLS}}
    if method == "tools/call":
        params = msg.get("params") or {}
        try:
            text, is_err = dispatch(params.get("name"), params.get("arguments") or {})
            return {"jsonrpc": "2.0", "id": msg_id,
                    "result": {"content": [{"type": "text", "text": text}], "isError": is_err}}
        except KeyError:
            return rpc_error(-32602, "未知工具：" + str(params.get("name")), msg_id)
        except Exception as e:
            return {"jsonrpc": "2.0", "id": msg_id,
                    "result": {"content": [{"type": "text", "text": "调用失败：%s" % e}],
                               "isError": True}}
    if msg_id is not None:
        return rpc_error(-32601, "未知方法：" + method)
    return None   # 通知（initialized 等）不回


def main():
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except ValueError:
            sys.stdout.write(json.dumps(rpc_error(-32700, "JSON 解析失败", None)) + "\n")
            sys.stdout.flush()
            continue
        try:
            out = handle(msg)
        except Exception as e:   # 兜底：任何内部异常都回成协议错误，绝不崩进程
            out = rpc_error(-32603, "内部错误：%s" % e, msg.get("id"))
        if out:
            sys.stdout.write(json.dumps(out, ensure_ascii=False) + "\n")
            sys.stdout.flush()


if __name__ == "__main__":
    main()
