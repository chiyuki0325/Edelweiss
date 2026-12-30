# 持久化

聊天档案保存外部事件，Session 保存 agent 的经历。两者各有自己的追加顺序。

```text
chat_events ← chat_messages          session_entries
            ← 附件引用                 ├─ response_item
                                     ├─ chat_item
                                     └─ compacted
```

## 数据归属

- `chat.persistence` 在同一事务内归档规范化事件、更新用户资料和消息指针。OneBot 收件箱也在该事务中确认。
- `agent.persistence` 管理 Session、运行记录、后台任务、信件与运行时事件。
- `llm.persistence` 管理模型请求及用量。

表定义见 [tables](tables/README.md)。时间字段使用 Unix 纳秒，供展示、查询和审计使用。

## 初始化

旧库迁移留到新系统能在空库上运行后处理。在此之前仅使用独立的新库验证。
