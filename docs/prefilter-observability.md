# 快速筛选阶段可观测性

## 统计口径

- `PASSED`：有效测量且达到阈值。
- `FAILED`：有效测量但未达到阈值；仅此状态计入速度不达标。
- `ERROR`：测试异常或结果无效；必须有错误码，`result_valid=false`，不得计入速度不达标。
- ERROR 错误码只允许：`TIMEOUT`、`CONNECTION_FAILED`、`DEPENDENCY_UNAVAILABLE`、`PARSE_ERROR`、`SCRIPT_EXCEPTION`、`ENV_ERROR`、`DATA_MISSING`、`RESULT_INVALID`、`UNKNOWN`。

## 事件结构

完整 JSON Schema 见 [prefilter-observability.schema.json](./prefilter-observability.schema.json)。事件以 JSON Lines 逐行保存。完整大结果写入外部存储，日志只保存 `raw_result_ref`；堆栈保留前 12 行和哈希。事件中的 node_id 保持可关联的节点 ID，input_digest 保存节点 ID 摘要；错误消息和堆栈须脱敏。

## 当前实现

`PrefilterObservability` 负责：
- 从预筛测量结果生成结构化事件，写入节点回执的 `download_prefilter.observability_event`。
- 按允许的错误码分类异常。
- 聚合 PASSED / FAILED / ERROR、错误码计数和已知可重试比例。
- 生成 Markdown 摘要。
- 对 ERROR 强制使用无效结果语义；错误节点不进入速度分布桶，也不增加 FAILED 计数。

## 根因分类规则

分类必须基于 exception_type、error_message、failure_category 等字段。证据不足时返回 UNKNOWN。分类建议不替代人工复核。每批 ERROR 建议抽取 10%～20% 人工复核，并优先覆盖 UNKNOWN、SCRIPT_EXCEPTION、PARSE_ERROR 及高频堆栈哈希。

## 报告口径

- 速度不达标数 = outcome=FAILED 且 result_valid=true 的记录数。
- 异常数 = outcome=ERROR 的记录数。
- ERROR 速度不达标数固定为 0。
- 重试比例的分母只包括 retryable 字段已知的 ERROR；缺失值不当作 false。
- 历史报告必须记录代码版本、阈值版本、统计时间范围和原始日志引用。
