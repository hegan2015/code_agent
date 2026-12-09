# 检索质量基准（30 条）

时间：2026-12-09 23:11:03　实例：http://127.0.0.1:8114

- 平均 recall@5：**0.889**
- 平均 MRR：**0.659**
- 平均首次命中位次：2.03

| query | recall@5 | MRR | hits |
|---|---|---|---|
| model-route | 0.50 | 0.25 | docs/功能说明.md, src/main/java/com/codeagent/agent/AgentLoop.java, src/main/java/com/codeagent/agent/IntentClassifier.java, src/main/java/com/codeagent/llm/ModelRouter.java, src/main/java/com/codeagent/web/ApiController.java |
| session-state | 1.00 | 0.25 | src/main/java/com/codeagent/question/SessionQuestionHost.java, src/main/java/com/codeagent/permission/SessionApprovalHost.java, src/main/java/com/codeagent/agent/SessionManager.java, src/main/java/com/codeagent/agent/AgentSession.java, src/main/java/com/codeagent/web/ApiController.java |
| sse | 1.00 | 0.50 | src/main/java/com/codeagent/web/ApiController.java, src/main/java/com/codeagent/web/SseHub.java, docs/操作手册.md, src/main/java/com/codeagent/store/SessionStore.java, src/main/java/com/codeagent/subagent/WorktreeManager.java |
| persistence | 1.00 | 1.00 | src/main/java/com/codeagent/store/SessionStore.java, docs/架构设计.md, src/main/java/com/codeagent/tool/builtin/Requirements.java, src/main/java/com/codeagent/config/AppProps.java, src/main/java/com/codeagent/tool/builtin/TaskLedger.java |
| permission | 1.00 | 0.50 | docs/功能说明.md, src/main/java/com/codeagent/permission/PermissionChain.java, src/main/java/com/codeagent/permission/PermissionDecision.java, docs/架构设计.md, docs/操作手册.md |
| approval-timeout | 1.00 | 0.50 | src/main/java/com/codeagent/web/ApiController.java, src/main/java/com/codeagent/permission/SessionApprovalHost.java, docs/操作手册.md, docs/功能说明.md, src/main/java/com/codeagent/agent/SessionManager.java |
| compact | 1.00 | 1.00 | src/main/java/com/codeagent/context/ContextManager.java, src/main/java/com/codeagent/tool/builtin/TodoListTool.java, docs/架构设计.md, src/main/java/com/codeagent/agent/SessionManager.java, src/main/java/com/codeagent/command/BuiltinCommands.java |
| budget | 1.00 | 0.25 | src/main/java/com/codeagent/context/ContextManager.java, src/main/java/com/codeagent/agent/SessionManager.java, src/main/java/com/codeagent/agent/AgentLoop.java, src/main/java/com/codeagent/context/BudgetBreakdown.java, src/main/java/com/codeagent/command/BuiltinCommands.java |
| cost | 0.50 | 0.33 | src/main/java/com/codeagent/command/BuiltinCommands.java, src/main/java/com/codeagent/llm/ModelRouter.java, src/main/java/com/codeagent/context/CostAccountant.java, docs/操作手册.md, docs/功能说明.md |
| subagent | 1.00 | 1.00 | src/main/java/com/codeagent/subagent/SubAgentRunner.java, src/main/java/com/codeagent/agent/AgentLoop.java, docs/架构设计.md, docs/功能说明.md, src/main/resources/static/app.css |
| worktree | 1.00 | 1.00 | src/main/java/com/codeagent/subagent/WorktreeManager.java, src/main/java/com/codeagent/web/ApiController.java, src/test/java/com/codeagent/subagent/SessionWorktreeTest.java, docs/架构设计.md, src/main/java/com/codeagent/context/ResourceGuard.java |
| mcp | 1.00 | 0.25 | src/main/java/com/codeagent/web/ApiController.java, docs/功能说明.md, src/main/java/com/codeagent/command/BuiltinCommands.java, src/main/java/com/codeagent/mcp/McpManager.java, src/main/java/com/codeagent/agent/AgentLoop.java |
| skills | 1.00 | 0.50 | src/main/java/com/codeagent/agent/AgentLoop.java, src/main/java/com/codeagent/skill/SkillsLoader.java, src/main/java/com/codeagent/command/BuiltinCommands.java, src/main/java/com/codeagent/tool/builtin/LoadSkillTool.java, src/main/java/com/codeagent/tool/builtin/ReadSkillResourceTool.java |
| memory | 1.00 | 0.50 | src/main/java/com/codeagent/command/BuiltinCommands.java, src/main/java/com/codeagent/memory/MemoryService.java, docs/功能说明.md, src/main/java/com/codeagent/tool/builtin/RememberTool.java, src/main/java/com/codeagent/tool/builtin/Assumptions.java |
| slash | 1.00 | 1.00 | src/main/java/com/codeagent/command/BuiltinCommands.java, src/main/java/com/codeagent/agent/AgentLoop.java, src/main/java/com/codeagent/context/CostAccountant.java, src/main/java/com/codeagent/web/ApiController.java, src/main/java/com/codeagent/llm/ModelRouter.java |
| vector | 0.50 | 1.00 | src/main/java/com/codeagent/index/VectorIndex.java, docs/功能说明.md, src/main/java/com/codeagent/store/SessionStore.java, docs/操作手册.md, src/main/java/com/codeagent/tool/builtin/SemanticSearchTool.java |
| file-index | 1.00 | 1.00 | src/main/java/com/codeagent/index/FileIndex.java, src/main/java/com/codeagent/store/SessionStore.java, README.md, docs/功能说明.md, src/main/java/com/codeagent/index/SymbolIndex.java |
| symbol-index | 1.00 | 0.50 | src/main/java/com/codeagent/tool/builtin/SymbolSearchTool.java, src/main/java/com/codeagent/index/SymbolIndex.java, docs/功能说明.md, docs/架构设计.md, src/main/java/com/codeagent/index/VectorIndex.java |
| team | 1.00 | 1.00 | src/main/java/com/codeagent/team/TeamRunner.java, src/main/java/com/codeagent/team/TeamToolProvider.java, src/main/java/com/codeagent/team/TeamLoader.java, docs/架构设计.md, docs/功能说明.md |
| prompts | 1.00 | 1.00 | src/main/java/com/codeagent/agent/SystemPrompts.java, docs/架构设计.md, README.md, src/main/java/com/codeagent/agent/AgentLoop.java, src/main/java/com/codeagent/store/SessionStore.java |
| hooks | 1.00 | 0.20 | src/main/java/com/codeagent/hook/HookEvent.java, src/main/java/com/codeagent/tool/ToolExecutor.java, src/main/java/com/codeagent/team/BuildLockHook.java, docs/架构设计.md, src/main/java/com/codeagent/hook/HookBus.java |
| checkpoint | 1.00 | 0.50 | src/main/java/com/codeagent/web/ApiController.java, src/main/java/com/codeagent/checkpoint/CheckpointService.java, docs/功能说明.md, src/main/java/com/codeagent/agent/AgentLoop.java, README.md |
| api | 1.00 | 0.50 | src/main/java/com/codeagent/web/SseHub.java, src/main/java/com/codeagent/web/ApiController.java, docs/架构设计.md, docs/功能说明.md, src/main/java/com/codeagent/agent/AgentLoop.java |
| ledger | 0.67 | 1.00 | src/main/java/com/codeagent/tool/builtin/TaskLedger.java, src/main/java/com/codeagent/tool/builtin/VerifyItemTool.java, src/main/java/com/codeagent/agent/SystemPrompts.java, src/test/java/com/codeagent/tool/TaskLedgerTest.java, src/main/java/com/codeagent/tool/builtin/TaskUpdateTool.java |
| tool-exec | 0.50 | 0.25 | docs/功能说明.md, docs/架构设计.md, src/main/java/com/codeagent/web/ApiController.java, src/main/java/com/codeagent/tool/ToolExecutor.java, src/main/java/com/codeagent/agent/WorkspaceWriteGate.java |
| en-model | 0.50 | 1.00 | src/main/java/com/codeagent/llm/ModelRouter.java, src/test/java/com/codeagent/index/SymbolIndexTest.java, src/main/java/com/codeagent/tool/builtin/SemanticSearchTool.java, src/test/java/com/codeagent/index/VectorIndexTest.java, src/main/java/com/codeagent/tool/builtin/WebSearchTool.java |
| en-restore | 1.00 | 0.50 | src/main/java/com/codeagent/context/ResourceGuard.java, src/main/java/com/codeagent/store/SessionStore.java, src/main/java/com/codeagent/web/ApiController.java, src/main/java/com/codeagent/subagent/WorktreeManager.java, src/main/java/com/codeagent/index/RemoteEmbedder.java |
| en-vector | 0.50 | 1.00 | src/main/java/com/codeagent/index/VectorIndex.java, src/test/java/com/codeagent/index/VectorIndexTest.java, src/main/java/com/codeagent/tool/builtin/SemanticSearchTool.java, src/main/java/com/codeagent/store/SessionStore.java, src/main/java/com/codeagent/index/IndexFiles.java |
| en-symbol | 1.00 | 1.00 | src/main/java/com/codeagent/index/SymbolIndex.java, src/main/java/com/codeagent/tool/builtin/SemanticSearchTool.java, src/main/java/com/codeagent/index/VectorIndex.java, src/test/java/com/codeagent/index/SymbolIndexTest.java, src/main/java/com/codeagent/context/PricingTable.java |
| en-memory | 1.00 | 0.50 | src/main/java/com/codeagent/command/BuiltinCommands.java, src/main/java/com/codeagent/agent/SystemPrompts.java, src/main/java/com/codeagent/memory/MemoryService.java, src/main/java/com/codeagent/tool/builtin/RememberTool.java, src/main/java/com/codeagent/llm/OpenAiCompatChatModel.java |
