package com.xmkjsoft.aigroupchat;

import jakarta.websocket.*;
import jakarta.websocket.server.ServerEndpoint;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

@Component
@ServerEndpoint("/ws/chat")
public class ChatWs {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Pattern SILENCE_PATTERN = Pattern.compile(
            "(闭嘴|安静|别说话|不要说话|先别说话|都别说话|让我说完|让我先说完|暂停|停一下|都安静|别吵|别讲了|住口|打住|消停|闭嘴吧|安静点|别bb|别说了|先别讲了)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern RESUME_PATTERN = Pattern.compile(
            "(可以说话了|继续说|恢复|继续讨论|开始吧|解除静音|好了说话吧|说完了你们说吧)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern MENTION_PATTERN = Pattern.compile("@(\\S+?)(?:\\s|$)");

    // @助手正则
    private static final Pattern ASSISTANT_PATTERN = Pattern.compile("@(AI助手|助手|小助手|智能助手)");

    private String groupId;
    private String username;

    @OnOpen
    public void onOpen(Session session) throws Exception {
        System.out.println("WebSocket onOpen: " + session.getRequestURI());
        Map<String, String> params = parseQuery(session.getRequestURI());
        String token = params.get("token");
        groupId = params.get("groupId");

        AiGroupChatTool tool = AiGroupChatApi.getTool();
        if (tool == null) {
            send(session, Map.of("type", "error", "message", "服务未初始化"));
            session.close();
            return;
        }

        AiGroupChatTool.User user = tool.findUserByToken(token);
        if (user == null) {
            send(session, Map.of("type", "error", "message", "未登录或token无效"));
            session.close();
            return;
        }

        AiGroupChatTool.Group group = tool.data().groups.get(groupId);
        if (group == null || !Objects.equals(group.ownerUsername, user.username)) {
            send(session, Map.of("type", "error", "message", "群聊不存在或无权限"));
            session.close();
            return;
        }

        username = user.username;

        synchronized (tool) {
            if (group.readIndexes == null) group.readIndexes = new LinkedHashMap<>();
            int total = group.messages == null ? 0 : group.messages.size();
            group.readIndexes.put(username, total);
            tool.save();
        }

        AiGroupChatApi.addWsSession(groupId, session);
        send(session, Map.of("type", "history", "messages", group.messages));
    }

    @OnMessage
    public void onMessage(String text, Session session) throws Exception {
        System.out.println("WebSocket message: " + text);
        JsonNode node = MAPPER.readTree(text);
        String content = safe(node.path("text").asText());
        if (content.isBlank()) return;

        AiGroupChatTool tool = AiGroupChatApi.getTool();

        // 检查是否是@助手
        java.util.regex.Matcher assistantMatcher = ASSISTANT_PATTERN.matcher(content);
        if (assistantMatcher.find()) {
            handleAssistantMention(content, tool);
            return;
        }

        boolean isSilenceCommand = SILENCE_PATTERN.matcher(content).find();
        boolean isResumeCommand = RESUME_PATTERN.matcher(content).find();

        List<String> mentionedNames = extractMentions(content);

        AiGroupChatTool.Message msg = new AiGroupChatTool.Message();
        msg.id = UUID.randomUUID().toString();
        msg.senderType = "USER";
        msg.senderName = username;
        msg.content = content;
        msg.createdAt = Instant.now().toString();

        synchronized (tool) {
            AiGroupChatTool.Group group = tool.data().groups.get(groupId);
            if (group == null) return;

            group.messages.add(msg);
            if (group.readIndexes == null) group.readIndexes = new LinkedHashMap<>();
            group.readIndexes.put(username, group.messages.size());

            if (isSilenceCommand) {
                int durationSeconds = extractDuration(content);
                for (AiGroupChatTool.AiMember ai : group.aiMembers) {
                    // 助手不受静默影响
                    if (!(ai instanceof AiGroupChatTool.AssistantMember)) {
                        tool.silenceAi(ai, durationSeconds);
                    }
                    ai.wasMentioned = false;
                }
                tool.save();

                AiGroupChatTool.Message sysMsg = new AiGroupChatTool.Message();
                sysMsg.id = UUID.randomUUID().toString();
                sysMsg.senderType = "SYSTEM";
                sysMsg.senderName = "系统";
                sysMsg.content = "🔇 " + username + " 让AI们安静 " + durationSeconds + " 秒（AI助手不受影响）";
                sysMsg.createdAt = Instant.now().toString();
                group.messages.add(sysMsg);

                AiGroupChatApi.broadcast(groupId, Map.of("type", "message", "message", sysMsg));
                AiGroupChatApi.broadcast(groupId, Map.of(
                        "type", "ai_silenced",
                        "duration", durationSeconds,
                        "message", "AI们将安静" + durationSeconds + "秒，AI助手可继续使用"
                ));
            }
            else if (isResumeCommand) {
                for (AiGroupChatTool.AiMember ai : group.aiMembers) {
                    if (!(ai instanceof AiGroupChatTool.AssistantMember)) {
                        ai.silentMode = false;
                        ai.silentUntil = 0;
                    }
                    ai.wasMentioned = false;
                }
                tool.save();

                AiGroupChatTool.Message sysMsg = new AiGroupChatTool.Message();
                sysMsg.id = UUID.randomUUID().toString();
                sysMsg.senderType = "SYSTEM";
                sysMsg.senderName = "系统";
                sysMsg.content = "🔊 " + username + " 让AI们恢复讨论";
                sysMsg.createdAt = Instant.now().toString();
                group.messages.add(sysMsg);

                AiGroupChatApi.broadcast(groupId, Map.of("type", "message", "message", sysMsg));
                AiGroupChatApi.broadcast(groupId, Map.of("type", "ai_resumed"));
            }
            else {
                if (!mentionedNames.isEmpty()) {
                    for (AiGroupChatTool.AiMember ai : group.aiMembers) {
                        if (mentionedNames.contains(ai.name) && !(ai instanceof AiGroupChatTool.AssistantMember)) {
                            if (ai.silentMode || System.currentTimeMillis() < ai.silentUntil) {
                                ai.wasMentioned = true;
                                System.out.println(ai.name + " 被@了，将打破静默回复");
                            }
                        }
                    }
                }
                tool.save();
            }
        }

        AiGroupChatApi.broadcast(groupId, Map.of("type", "message", "message", msg));
    }

    private void handleAssistantMention(String content, AiGroupChatTool tool) {
        // 提取问题内容（去掉@助手部分）
        String question = content.replaceAll("@(AI助手|助手|小助手|智能助手)", "").trim();
        if (question.isBlank()) {
            question = "你好，请介绍一下自己";
        }

        synchronized (tool) {
            AiGroupChatTool.Group group = tool.data().groups.get(groupId);
            if (group == null) return;

            AiGroupChatTool.AssistantMember assistant = tool.getAssistant(group);
            if (assistant == null) {
                // 群聊没有助手，提示群主添加
                AiGroupChatTool.Message tipMsg = new AiGroupChatTool.Message();
                tipMsg.id = UUID.randomUUID().toString();
                tipMsg.senderType = "SYSTEM";
                tipMsg.senderName = "系统";
                tipMsg.content = "⚠️ 群聊暂无AI助手，请联系群主添加";
                tipMsg.createdAt = Instant.now().toString();
                group.messages.add(tipMsg);
                tool.save();
                AiGroupChatApi.broadcast(groupId, Map.of("type", "message", "message", tipMsg));
                return;
            }

            // 检查权限
            if (tool.canMentionAssistant(group, username, assistant.name)
                    || (group.ownerUsername != null && group.ownerUsername.equals(username))) {
                // 已授权，直接调用
                handleDirectAssistantCall(group, assistant, question);
            } else {
                // 需要请求授权
                AiGroupChatTool.AssistantRequest request = tool.requestAssistantMention(
                        groupId, username, assistant.name, question);

                // 添加提示消息
                AiGroupChatTool.Message tipMsg = new AiGroupChatTool.Message();
                tipMsg.id = UUID.randomUUID().toString();
                tipMsg.senderType = "SYSTEM";
                tipMsg.senderName = "系统";
                tipMsg.content = "🔔 " + username + " 想要@AI助手，已向群主发送授权请求";
                tipMsg.createdAt = Instant.now().toString();
                group.messages.add(tipMsg);
                tool.save();
                AiGroupChatApi.broadcast(groupId, Map.of("type", "message", "message", tipMsg));

                // 通知群主
                AiGroupChatApi.broadcast(groupId, Map.of(
                        "type", "assistant_request",
                        "requestId", request.id,
                        "requester", username,
                        "assistantName", assistant.name,
                        "messagePreview", question.length() > 50 ? question.substring(0, 50) + "..." : question
                ));
            }
        }
    }

    private void handleDirectAssistantCall(AiGroupChatTool.Group group,
                                           AiGroupChatTool.AssistantMember assistant,
                                           String question) {
        // 添加用户消息
        AiGroupChatTool.Message userMsg = new AiGroupChatTool.Message();
        userMsg.id = UUID.randomUUID().toString();
        userMsg.senderType = "USER";
        userMsg.senderName = username;
        userMsg.content = "@" + assistant.name + " " + question;
        userMsg.createdAt = Instant.now().toString();
        group.messages.add(userMsg);

        AiGroupChatTool tool = AiGroupChatApi.getTool();
        tool.save();
        AiGroupChatApi.broadcast(group.id, Map.of("type", "message", "message", userMsg));

        // 添加思考中提示
        AiGroupChatTool.Message thinkingMsg = new AiGroupChatTool.Message();
        thinkingMsg.id = UUID.randomUUID().toString();
        thinkingMsg.senderType = "SYSTEM";
        thinkingMsg.senderName = "系统";
        thinkingMsg.content = "🤔 " + assistant.name + " 正在思考中...";
        thinkingMsg.createdAt = Instant.now().toString();
        group.messages.add(thinkingMsg);
        tool.save();
        AiGroupChatApi.broadcast(group.id, Map.of("type", "message", "message", thinkingMsg));

        // 异步调用AI
        AiGroupChatApi.EXECUTOR.submit(() -> {
            try {
                String reply = tool.callDeepSeekAssistant(group, assistant, question);

                // 移除思考中提示
                synchronized (tool) {
                    AiGroupChatTool.Group latest = tool.data().groups.get(group.id);
                    if (latest != null && latest.messages != null) {
                        latest.messages.removeIf(m -> m != null && m.content != null && m.content.contains("正在思考中"));
                    }
                }

                if (reply != null && !reply.isBlank()) {
                    AiGroupChatTool.Message msg = new AiGroupChatTool.Message();
                    msg.id = UUID.randomUUID().toString();
                    msg.senderType = "AI";
                    msg.senderName = assistant.name;
                    msg.content = reply.trim();
                    msg.createdAt = Instant.now().toString();

                    synchronized (tool) {
                        AiGroupChatTool.Group latest = tool.data().groups.get(group.id);
                        if (latest != null) {
                            latest.messages.add(msg);
                            tool.save();
                        }
                    }

                    AiGroupChatApi.broadcast(group.id, Map.of("type", "message", "message", msg));
                } else {
                    // 发送错误消息
                    AiGroupChatTool.Message errMsg = new AiGroupChatTool.Message();
                    errMsg.id = UUID.randomUUID().toString();
                    errMsg.senderType = "SYSTEM";
                    errMsg.senderName = "系统";
                    errMsg.content = "❌ " + assistant.name + " 暂时无法回复，请稍后再试";
                    errMsg.createdAt = Instant.now().toString();

                    synchronized (tool) {
                        AiGroupChatTool.Group latest = tool.data().groups.get(group.id);
                        if (latest != null) {
                            latest.messages.add(errMsg);
                            tool.save();
                        }
                    }
                    AiGroupChatApi.broadcast(group.id, Map.of("type", "message", "message", errMsg));
                }
            } catch (Exception e) {
                e.printStackTrace();
                // 移除思考中提示
                synchronized (tool) {
                    AiGroupChatTool.Group latest = tool.data().groups.get(group.id);
                    if (latest != null && latest.messages != null) {
                        latest.messages.removeIf(m -> m != null && m.content != null && m.content.contains("正在思考中"));
                    }
                }

                AiGroupChatTool.Message errMsg = new AiGroupChatTool.Message();
                errMsg.id = UUID.randomUUID().toString();
                errMsg.senderType = "SYSTEM";
                errMsg.senderName = "系统";
                errMsg.content = "❌ " + assistant.name + " 调用失败：" + e.getMessage();
                errMsg.createdAt = Instant.now().toString();

                synchronized (tool) {
                    AiGroupChatTool.Group latest = tool.data().groups.get(group.id);
                    if (latest != null) {
                        latest.messages.add(errMsg);
                        tool.save();
                    }
                }
                AiGroupChatApi.broadcast(group.id, Map.of("type", "message", "message", errMsg));
            }
        });
    }

    private List<String> extractMentions(String content) {
        List<String> mentions = new ArrayList<>();
        if (content == null) return mentions;
        java.util.regex.Matcher matcher = MENTION_PATTERN.matcher(content);
        while (matcher.find()) {
            String name = matcher.group(1);
            if (name != null && !name.isBlank() && !name.equals("AI助手") && !name.equals("助手")
                    && !name.equals("小助手") && !name.equals("智能助手")) {
                mentions.add(name);
            }
        }
        return mentions;
    }

    private int extractDuration(String content) {
        Pattern secondPattern = Pattern.compile("(\\d+)\\s*秒");
        Pattern minutePattern = Pattern.compile("(\\d+)\\s*分钟");

        java.util.regex.Matcher secondMatcher = secondPattern.matcher(content);
        if (secondMatcher.find()) {
            int seconds = Integer.parseInt(secondMatcher.group(1));
            return Math.min(300, Math.max(10, seconds));
        }

        java.util.regex.Matcher minuteMatcher = minutePattern.matcher(content);
        if (minuteMatcher.find()) {
            int minutes = Integer.parseInt(minuteMatcher.group(1));
            return Math.min(300, minutes * 60);
        }

        if (content.contains("一会") || content.contains("一下")) return 30;
        if (content.contains("几分钟")) return 120;
        if (content.contains("半小时")) return 1800;

        return 60;
    }

    @OnClose
    public void onClose(Session session, CloseReason closeReason) {
        System.out.println("WebSocket closed: " + closeReason);
        if (groupId != null) AiGroupChatApi.removeWsSession(groupId, session);
    }

    @OnError
    public void onError(Session session, Throwable throwable) {
        System.out.println("WebSocket error:");
        throwable.printStackTrace();
    }

    private static void send(Session session, Object payload) throws Exception {
        session.getAsyncRemote().sendText(MAPPER.writeValueAsString(payload));
    }

    private static Map<String, String> parseQuery(URI uri) {
        Map<String, String> map = new HashMap<>();
        String query = uri.getQuery();
        if (query == null || query.isBlank()) return map;
        for (String part : query.split("&")) {
            String[] arr = part.split("=", 2);
            if (arr.length == 2) {
                map.put(URLDecoder.decode(arr[0], StandardCharsets.UTF_8),
                        URLDecoder.decode(arr[1], StandardCharsets.UTF_8));
            }
        }
        return map;
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }
}