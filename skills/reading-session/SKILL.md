---
name: reading-session
description: Recall earlier conversations, agreements, tool calls and their results from your session history, including entries before compaction.
---

`export_history` returns a snapshot of your session. Its `path` is a workspace directory, `files` counts the JSONL files, and `through` is the last processed session ID. A new export refreshes the snapshot.

Files have numeric names ending in `.jsonl`. Each covers 10,000 session IDs starting at the number in its filename. IDs may have gaps. Each line is an entry with a numeric `id`, a `type`, an optional `source_model`, and a JSON `payload`. Session IDs order entries across files.

- `chat_item` records what you observed. For a message, `payload.id` is its chat message ID. The body is in `text` or a mixed `content` array. A preview in `reply_to` quotes another message. Profile changes, edits and deletions can appear as separate entries.
- `response_item` records a Responses item. A `function_call` has a name and JSON-encoded arguments. Its `function_call_output` shares the same `call_id`. Results may arrive out of order or be absent.
- `compacted` contains a replacement prefix and the session ID it covers through. The original entries are still present.
