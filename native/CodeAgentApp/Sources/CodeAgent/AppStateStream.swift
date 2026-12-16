import Foundation
import SwiftUI
import AppKit

@MainActor
extension AppState {
    // MARK: 事件流

    func handle(event name: String, payload p: J, sessionID id: String) {
        guard id == selectedID else { return }
        // v2 统一对话块：snapshot 全量、patch 增量；原始事件只保留旁路状态
        if name == "timeline" {
            applyTimeline(p)
            return
        }
        // 尾段续发的通知不渲染（缓存已经在屏，插入提示行反而打断）
        if name == "replay_notice", p["tail"].boolOr() { return }
        // queue_changed 只是队列状态通知：与 B/S 一致，不进时间线，避免刷屏
        // hello 每次连接都会下发且不落盘：进时间线会随缓存逐次启动累积「事件流已连接」行
        if !tlV2 && name != "queue_changed" && name != "hello" && name != "session_gone" {
            appendTimeline(name, p)
        }
        switch name {
        case "permission_ask":
            let a = Approval.from(p)
            // 回放的历史 permission_ask 不代表仍在待审批：只认快照/轮询给出的 pending 集合（B/S 同款）
            let replayed = p["replayed"].boolOr()
            if replayed, !pendingApprovalIDs.contains(a.id) { break }
            pendingApprovalIDs.insert(a.id)
            if !approvals.contains(where: { $0.id == a.id }) { approvals.append(a) }
            if !replayed, notifyOnApproval {
                Notifier.shared.approval(
                    sessionID: id, requestID: a.id,
                    title: "待审批 · \(a.tool)",
                    body: a.reason.isEmpty ? a.command : "\(a.reason)\n\(a.command)")
            }
        case "permission_result":
            let rid = p["request_id"].text
            approvals.removeAll { $0.id == rid }
            pendingApprovalIDs.remove(rid)
            Notifier.shared.clearApproval(sessionID: id, requestID: rid)
        case "question_ask":
            let qid = p["request_id"].text
            guard !qid.isEmpty else { break }
            // 历史回放的提问不代表仍在等待：只认 GET/实时结果给出的 pending 集合（与审批同款）
            let replayedQ = p["replayed"].boolOr()
            if replayedQ {
                if pendingQuestionIDs.contains(qid) { askSubmitted.remove(qid) }
                break
            }
            pendingQuestionIDs.insert(qid)
            askSubmitting.remove(qid)
            askSubmitted.remove(qid)
            if notifyOnApproval {
                let first = p["questions"].array.first?["question"].text ?? ""
                Notifier.shared.info(title: "需要你拍板", body: first)
            }
        case "question_result":
            let qid = p["request_id"].text
            pendingQuestionIDs.remove(qid)
            askSubmitting.remove(qid)
            askSubmitted.remove(qid)
        case "cost_notice":
            if notifyOnCost {
                Notifier.shared.info(title: "成本提醒", body: p["message"].text.isEmpty ? p["note"].text : p["message"].text)
            }
        case "model_switch":
            break
        case "error":
            let msg = p["message"].text.isEmpty ? p["error"].text : p["message"].text
            Notifier.shared.failure(sessionID: id, title: "会话出错", body: msg)
        case "result":
            let status = p["status"].text
            if status != "success" {
                Notifier.shared.failure(sessionID: id, title: "本轮未完成（\(status)）",
                                        body: p["stop_reason"].text)
            }
            if snapshot?["mode"].text == "PLAN", status != "failed",
               !p["final_text"].text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                ui.planText = p["final_text"].text
            }
            // 轮末把本轮变更固化成历史范围，供改动面板切换（对应 B/S turnChanges）
            // result 事件的 rounds=会话绝对轮次、turn_rounds=本轮轮数，回放与直播同源
            // changed_files 是服务端按轮固化的清单成员（path/kind），不含行数；
            // 合并时保留本轮工具结果已带的 before/after，行数由正文现算，列表与详情同源
            if let auth = Self.turnFiles(from: p) {
                let prev = Dictionary(turnFiles.map { ($0.path, $0) }, uniquingKeysWith: { a, _ in a })
                turnFiles = auth.map { f in
                    var g = f
                    if let old = prev[f.path] {
                        g.before = old.before ?? g.before
                        g.after = old.after ?? g.after
                    }
                    Self.recount(&g)
                    return g
                }
                if let idx = timeline.lastIndex(where: { $0.event == "result" }) {
                    timeline[idx].turnFilesSnap = turnFiles
                }
            }
            if !turnFiles.isEmpty {
                let df = DateFormatter()
                df.dateFormat = "HH:mm"
                turnHistory.insert(TurnChangeSet(time: df.string(from: Date()),
                                                 rounds: p["turn_rounds"].intOr(0),
                                                 endRound: p["rounds"].intOr(snapshot?["rounds"].intOr(0) ?? 0),
                                                 files: turnFiles), at: 0)
                if turnHistory.count > 30 { turnHistory.removeLast() }
            }
            if !(ui.chgScope == -2 && ui.changesMeta?["is_repo"].boolOr() == false) { ui.chgScope = -1 }
            scheduleRefresh(id)
        case "queue_changed":
            scheduleRefresh(id)
        case "budget":
            // 每轮开始下发：头部上下文条/轮次/累计即时更新，和 B/S paintBudget 一致
            liveBudget = p
            if let r = p["rounds"].int { liveCumRounds = r }
            // 每轮都校准「本轮任务」窗口：本轮若没有 TaskUpdate，只能靠 budget 把起点翻到新轮
            if let tr = p["turn_start_round"].int, tr != turnStartRound {
                turnStartRound = tr
                turnTasks = scopedTasks
            }
            if Self.debugEvents {
                print("[hdr] budget turn=\(p["turn_rounds"].intOr(0))/\(p["max_rounds"].intOr(0)) rounds=\(p["rounds"].int ?? -1)")
            }
        case "plan_approved":
            ui.planText = ""
        case "compressed", "compacting", "checkpoint_reverted", "worktree":
            break
        case "todos":
            let arr = p["todos"].array.isEmpty ? p.array : p["todos"].array
            if Self.debugEvents, let f = arr.first {
                print("[dbg] todos rows=\(arr.count) pkeys=\(p.keys.joined(separator: ",")) firstKeys=\(f.keys.joined(separator: ",")) c0=[\(f["content"].text.prefix(24))]")
            }
            turnSteps = Self.steps(from: arr)
        case "tasks":
            // 台账字段是 content/status；dropped 保留在清单里（⊘ 划线），计数时排除
            let all = p["tasks"].array
            if Self.debugEvents, let f = all.first {
                print("[dbg] tasks rows=\(all.count) empties=\(all.filter { $0["content"].text.isEmpty }.count) pkeys=\(p.keys.joined(separator: ",")) firstKeys=\(f.keys.joined(separator: ",")) c0=[\(f["content"].text.prefix(24))]")
            }
            if let tr = p["turn_start_round"].int { turnStartRound = tr }
            tasks = all.map { TurnStep(status: $0["status"].text, text: $0["content"].text,
                                       updatedRound: $0["updated_round"].intOr(0),
                                       createdRound: $0["created_round"].intOr(0)) }
                .filter { !$0.text.isEmpty }
            turnTasks = scopedTasks
        case "tool_result":
            // change（before/after）挂在 tool_result 上，不在 tool_call
            let ch = p["change"]
            if ch.exists, !ch["path"].text.isEmpty {
                let path = ch["path"].text
                let kind = ch["kind"].text
                if let i = turnFiles.firstIndex(where: { $0.path == path }) {
                    // 累计本轮首写前 → 末写后；行数每次按这对正文现算，与详情同一份 diff
                    if turnFiles[i].before == nil { turnFiles[i].before = ch["before"].string }
                    turnFiles[i].after = ch["after"].string ?? turnFiles[i].after
                    if !kind.isEmpty { turnFiles[i].kind = kind }
                    Self.recount(&turnFiles[i])
                } else {
                    var f = TurnFile(path: path, add: 0, del: 0,
                                     before: ch["before"].string, after: ch["after"].string,
                                     kind: kind)
                    Self.recount(&f)
                    turnFiles.append(f)
                }
            }
        case "user_message":
            // B/S：queued 只进队列；steered 是同一轮内的插话，都不开启新轮
            guard !p["queued"].boolOr(), !p["steered"].boolOr() else { break }
            turnSteps = []
            turnTasks = []
            turnStartRound = nil
            turnFiles = []
            ui.turnSummaryOpen = false
            ui.allDetail = nil
        default:
            break
        }
    }

    static func steps(from rows: [J]) -> [TurnStep] {
        rows.map { TurnStep(status: $0["status"].text,
                            text: $0["content"].text.isEmpty ? $0["title"].text : $0["content"].text) }
    }

    /// result / 快照里的文件清单（path/kind）：行数已不随清单下发，由正文现算
    static func turnFiles(from p: J) -> [TurnFile]? {
        guard p["changed_files"].exists else { return nil }
        return fileList(p["changed_files"])
    }

    static func fileList(_ j: J) -> [TurnFile] {
        j.array.compactMap { f in
            let path = f["path"].text
            guard !path.isEmpty else { return nil }
            let kind = f["kind"].text
            return TurnFile(path: path, add: 0, del: 0,
                            before: kind == "created" ? "" : nil, after: nil, kind: kind)
        }
    }

    /// 清单行数 = 详情头部同一份 diff 的结果：有正文就现算，两处不可能不一致。
    /// 没有正文（重启后仅剩服务端清单）时保持 add/del 不变，由视图按 hasStat 隐藏
    static func recount(_ f: inout TurnFile) {
        guard let b = f.before, let a = f.after else { return }
        let c = DiffViewer.counts(b, a)
        f.add = c.add
        f.del = c.del
    }

    func appendTimeline(_ name: String, _ p: J) {
        // 历史回放：服务端把整段思考随 assistant message 落盘（thinking/thinking_ms），
        // 先补一条已结束的「已思考」行，顺序与实时流一致（思考在工具调用之前）
        if name == "message", p["role"].text == "assistant",
           let t = TimelineItem.replayThinking(fromMessage: p, maxDetail: maxDetail) {
            timeline.append(t)
        }
        // AskUserQuestion 已由提问卡呈现：对应工具调用/结果不再重复成行
        if name == "tool_call",
           (p["name"].text.isEmpty ? p["tool"].text : p["name"].text) == "AskUserQuestion" {
            if let tuid = p["tool_use_id"].string, !tuid.isEmpty { askToolIDs.insert(tuid) }
            return
        }
        if name == "tool_result", let tuid = p["tool_use_id"].string, !tuid.isEmpty,
           askToolIDs.remove(tuid) != nil { return }
        if name == "question_ask" {
            let qid = p["request_id"].text
            // 重连/续传可能重复下发同一提问：只建一张卡
            if qid.isEmpty || timeline.contains(where: {
                $0.event == "question_ask" && $0.payload["request_id"].text == qid
            }) { return }
        }
        if name == "question_result" {
            let qid = p["request_id"].text
            // 结果原地回写到提问卡；卡已被缓存裁掉时不再补行
            if let i = timeline.lastIndex(where: {
                $0.event == "question_ask" && $0.payload["request_id"].text == qid
            }) {
                timeline[i].askResult = p
                timeline[i].resulted = true
            }
            return
        }
        // 旧轨迹的「你」行没有 images（当时未落附件）：message(user) 记录里的 dataURL 补到该行。
        // 按正文对齐：steered 消息的 message 记录先于 user_message 落盘，错配会挂到上一轮。
        if name == "message", p["role"].text == "user", !p["images"].array.isEmpty,
           let i = timeline.lastIndex(where: {
               $0.event == "user_message" && $0.payload["images"].array.isEmpty
                   && $0.fallbackImages.isEmpty && $0.payload["text"].text == p["content"].text
           }) {
            timeline[i].fallbackImages = p["images"].array
        }
        guard var item = TimelineItem.from(event: name, payload: p, maxDetail: maxDetail) else { return }
        if name == "result" { item.turnFilesSnap = turnFiles }
        // 思考是逐字推的：同一条消息的 delta 合并成一行，否则时间线全是碎片
        if name == "thinking", let mid = p["message_id"].text.isEmpty ? nil : p["message_id"].string,
           lastThinkingID == mid, var last = timeline.last {
            last.detail = TimelineItem.clip(last.detail + item.detail, 600)
            last.fullText += item.payload["delta"].text.isEmpty ? item.payload["content"].text : item.payload["delta"].text
            // 流式期间不置 endedAt：下一个非思考事件到达时才收口（对应 B/S closeThinking），
            // 否则思考刚开始就被标成「已思考」，永远看不到「思考中…」
            timeline[timeline.count - 1] = last
            return
        }
        // 与 B/S errAgg 同款：同签名错误连续到达合并进最后一张错误卡并累计 ×N，避免刷屏
        if name == "error", var last = timeline.last, last.event == "error",
           last.endedAt == nil, TimelineItem.errorSig(last.payload) == TimelineItem.errorSig(item.payload) {
            last.mergeCount += 1
            last.payload = item.payload
            last.detail = item.detail
            last.fullText = item.fullText
            last.level = item.level
            last.ts = Date()
            timeline[timeline.count - 1] = last
            return
        }
        lastThinkingID = name == "thinking" ? p["message_id"].string : nil
        if let last = timeline.last, last.endedAt == nil,
           last.event == "thinking" || last.event == "error" {
            timeline[timeline.count - 1].endedAt = Date()
        }
        // 新一轮/一轮收口：压缩聚合断点
        if (name == "user_message" && !p["queued"].boolOr()) || name == "result" {
            compactAggIndex = nil
        }
        // 与 B/S compactAgg 同款：同一轮内的 compressed 合并成一行 ×N。
        // B/S 把压缩行挂在轮次容器外，工具卡/助手消息进不了 stream 末位，所以整轮都能合并；
        // 原生时间线是平铺的，按聚合行下标合并，跨过中间的工具行，到 user_message/result 才收口。
        let isCompact = name == "compressed"
        if isCompact {
            let cb = item.payload["before_tokens"].intOr(0)
            let ca = item.payload["after_tokens"].intOr(0)
            let k = TimelineItem.kindLabel(item.payload["kind"].text)
            if let idx = compactAggIndex, idx < timeline.count, timeline[idx].event == "compressed" {
                var last = timeline[idx]
                last.mergeCount += 1
                last.aggSaved += max(0, cb - ca)
                if !k.isEmpty && !last.aggKinds.contains(k) { last.aggKinds.append(k) }
                last.payload = item.payload
                last.title = TimelineItem.compactOutcomeText(count: last.mergeCount, saved: last.aggSaved,
                                                             kinds: last.aggKinds, p: item.payload)
                // 摘要只保留最新一条；告警一旦出现就维持告警色（B/S a.warn 同样只升不降）
                if !item.detail.isEmpty {
                    last.detail = item.detail
                    last.fullText = item.fullText
                }
                if item.level == .warn { last.level = .warn }
                last.ts = Date()
                timeline[idx] = last
                return
            }
            item.aggSaved = max(0, cb - ca)
            item.aggKinds = k.isEmpty ? [] : [k]
        }
        // 与 B/S 一致：tool_result 不单独成卡，回写进对应的 tool_call 卡（按 tool_use_id 配对）
        if name == "tool_result" {
            let tuid = p["tool_use_id"].text
            let idx = timeline.lastIndex(where: { $0.event == "tool_call" && !$0.resulted
                && (tuid.isEmpty || $0.toolUseID == nil || $0.toolUseID == tuid) })
                ?? timeline.lastIndex(where: { $0.event == "tool_call" && !$0.resulted })
            if let i = idx {
                var it = timeline[i]
                TimelineItem.applyResult(&it, p)
                timeline[i] = it
                return
            }
        }
        // 子代理心跳按 task_id 聚合成一张可更新卡（对应 B/S paintSubAgent）
        if name.hasPrefix("subagent_"), !p["task_id"].text.isEmpty {
            let tid = p["task_id"].text
            var idx = subIdx[tid].flatMap { i in
                i < timeline.count && timeline[i].subID == tid ? i : nil
            }
            if idx == nil { idx = timeline.lastIndex(where: { $0.subID == tid }) }
            if let i = idx {
                subIdx[tid] = i
                var it = timeline[i]
                it.level = item.level
                it.icon = item.icon
                it.title = item.title
                it.detail = item.detail
                it.payload = item.payload
                it.resulted = name == "subagent_done"
                timeline[i] = it
                return
            }
        }
        item.detail = TimelineItem.clip(item.detail, maxDetail)
        timeline.append(item)
        if isCompact { compactAggIndex = timeline.count - 1 }
        if let sid = item.subID { subIdx[sid] = timeline.count - 1 }
        // 超限按批裁剪：逐条 removeFirst 会把回放拖成 O(n²)
        if timeline.count > maxTimeline + 300 {
            let drop = timeline.count - maxTimeline
            timeline.removeFirst(drop)
            subIdx = subIdx.compactMapValues { $0 >= drop ? $0 - drop : nil }
            if let ci = compactAggIndex { compactAggIndex = ci >= drop ? ci - drop : nil }
        }
    }
}
