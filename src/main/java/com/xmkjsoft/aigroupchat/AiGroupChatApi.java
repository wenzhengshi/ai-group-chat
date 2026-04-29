package com.xmkjsoft.aigroupchat;

import jakarta.annotation.PostConstruct;
import jakarta.websocket.Session;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.socket.server.standard.ServerEndpointExporter;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

@RestController
@RequestMapping("/api")
@Component
public class AiGroupChatApi {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final ScheduledExecutorService EXECUTOR = Executors.newScheduledThreadPool(16);
    private static final Map<String, List<Session>> WS_GROUP_SESSIONS = new ConcurrentHashMap<>();
    private static final Map<String, Long> USER_MESSAGE_COOLDOWN = new ConcurrentHashMap<>();
    private static AiGroupChatTool TOOL;

    @Value("${deepseek.api.key}")
    private String apiKey;

    @Value("${deepseek.base-url:https://api.deepseek.com}")
    private String baseUrl;

    @Value("${deepseek.model:deepseek-chat}")
    private String model;

    @Value("${deepseek.model-pro:deepseek-chat}")
    private String modelPro;

    @Value("${ai.data.file:./data/ai_group_chat.json}")
    private String dataFile;

    @PostConstruct
    public void init() {
        TOOL = new AiGroupChatTool(dataFile, apiKey, baseUrl, model, modelPro);
        TOOL.load();
        for (AiGroupChatTool.Group group : TOOL.data().groups.values()) {
            startGroupLoop(group.id);
        }
    }

    public static AiGroupChatTool getTool() {
        return TOOL;
    }

    public static void addWsSession(String groupId, Session session) {
        WS_GROUP_SESSIONS.computeIfAbsent(groupId, k -> new CopyOnWriteArrayList<>()).add(session);
    }

    public static void removeWsSession(String groupId, Session session) {
        WS_GROUP_SESSIONS.getOrDefault(groupId, List.of()).remove(session);
    }

    public static void broadcast(String groupId, Object payload) {
        List<Session> sessions = WS_GROUP_SESSIONS.getOrDefault(groupId, List.of());
        String json;
        try {
            json = MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            return;
        }
        for (Session session : sessions) {
            try {
                if (session.isOpen()) session.getAsyncRemote().sendText(json);
            } catch (Exception ignored) {}
        }
    }

    public static void silenceAIsAfterUserMessage(String groupId, String username) {
        synchronized (TOOL) {
            AiGroupChatTool.Group group = TOOL.data().groups.get(groupId);
            if (group == null) return;

            long now = System.currentTimeMillis();
            String key = groupId + "_" + username;
            long lastSilence = USER_MESSAGE_COOLDOWN.getOrDefault(key, 0L);

            int silenceSeconds = 30;
            if (now - lastSilence < 10000) {
                silenceSeconds = 60;
            }

            for (AiGroupChatTool.AiMember ai : group.aiMembers) {
                TOOL.silenceAi(ai, silenceSeconds);
            }

            USER_MESSAGE_COOLDOWN.put(key, now);

            broadcast(groupId, Map.of(
                    "type", "ai_silenced",
                    "duration", silenceSeconds,
                    "message", "AI们将安静" + silenceSeconds + "秒"
            ));
        }
    }

    private static int unreadCount(AiGroupChatTool.Group group, String username) {
        if (group == null || username == null) return 0;
        if (group.readIndexes == null) group.readIndexes = new LinkedHashMap<>();
        int readIndex = group.readIndexes.getOrDefault(username, 0);
        int total = group.messages == null ? 0 : group.messages.size();
        return Math.max(0, total - readIndex);
    }

    private static boolean shouldPauseByUnread(AiGroupChatTool.Group group) {
        if (group == null || group.ownerUsername == null) return false;
        return unreadCount(group, group.ownerUsername) >= 99;
    }

    private static boolean shouldAiSpeakDynamic(AiGroupChatTool.Group group, AiGroupChatTool.AiMember ai) {
        if (ai instanceof AiGroupChatTool.AssistantMember) return false; // 助手不主动发言

        if (group.messages == null || group.messages.isEmpty()) {
            return Math.random() < 0.5;
        }

        int start = Math.max(0, group.messages.size() - 5);
        int userMessageCount = 0;
        long lastUserMessageTime = 0;

        for (int i = start; i < group.messages.size(); i++) {
            AiGroupChatTool.Message msg = group.messages.get(i);
            if (msg != null && "USER".equals(msg.senderType)) {
                userMessageCount++;
                try {
                    lastUserMessageTime = Instant.parse(msg.createdAt).toEpochMilli();
                } catch (Exception e) {}
            }
        }

        long now = System.currentTimeMillis();

        if (now - lastUserMessageTime < 5000) return false;
        if (userMessageCount >= 3) return false;

        boolean isMentioned = false;
        for (int i = start; i < group.messages.size(); i++) {
            AiGroupChatTool.Message msg = group.messages.get(i);
            if (msg != null && msg.content != null && msg.content.contains("@" + ai.name)) {
                isMentioned = true;
                break;
            }
        }
        if (isMentioned) return Math.random() < 0.9;

        boolean hasQuestion = false;
        for (int i = start; i < group.messages.size(); i++) {
            AiGroupChatTool.Message msg = group.messages.get(i);
            if (msg != null && msg.content != null &&
                    (msg.content.contains("？") || msg.content.contains("?"))) {
                hasQuestion = true;
                break;
            }
        }
        if (hasQuestion) return Math.random() < 0.6;

        double baseProb = 0.20;
        if (ai.personality.contains("激进") || ai.personality.contains("话痨")) baseProb += 0.1;
        else if (ai.personality.contains("谨慎") || ai.personality.contains("温和")) baseProb -= 0.05;

        int totalMessages = group.messages.size();
        if (totalMessages > 50) baseProb -= 0.05;

        return Math.random() < Math.max(0.05, Math.min(0.4, baseProb));
    }

    private static void startGroupLoop(String groupId) {
        AiGroupChatTool.Group group = TOOL.data().groups.get(groupId);
        if (group == null) return;
        if (group.loopStarted) return;
        group.loopStarted = true;
        EXECUTOR.scheduleWithFixedDelay(() -> {
            try {
                aiTick(groupId);
            } catch (Exception e) {
                e.printStackTrace();
            }
        }, 3, 5, TimeUnit.SECONDS);
    }

    private static void aiTick(String groupId) throws Exception {
        AiGroupChatTool.Group group;
        synchronized (TOOL) {
            group = TOOL.data().groups.get(groupId);
            if (group == null || group.stopped || shouldPauseByUnread(group)) return;
        }

        List<AiGroupChatTool.AiMember> shuffled = new ArrayList<>(group.aiMembers);
        Collections.shuffle(shuffled);

        for (AiGroupChatTool.AiMember ai : shuffled) {
            // 跳过助手（助手不主动发言，只响应@）
            if (ai instanceof AiGroupChatTool.AssistantMember) continue;

            // 检查是否被@（需要立即回复）
            boolean isMentioned = false;
            synchronized (TOOL) {
                isMentioned = ai.wasMentioned;
                if (isMentioned) {
                    ai.wasMentioned = false;
                    long oldSilentUntil = ai.silentUntil;
                    ai.silentUntil = 0;
                    ai.silentMode = false;
                    TOOL.save();

                    int thinkTime = 300 + new Random().nextInt(1500);
                    Thread.sleep(thinkTime);

                    String reply = TOOL.callDeepSeek(group, ai);
                    if (reply != null && !reply.isBlank()) {
                        AiGroupChatTool.Message msg = new AiGroupChatTool.Message();
                        msg.id = UUID.randomUUID().toString();
                        msg.senderType = "AI";
                        msg.senderName = ai.name;
                        msg.content = reply.trim();
                        msg.createdAt = Instant.now().toString();

                        synchronized (TOOL) {
                            AiGroupChatTool.Group latest = TOOL.data().groups.get(groupId);
                            if (latest != null && !latest.stopped) {
                                latest.messages.add(msg);
                                ai.speakTimes.add(System.currentTimeMillis());
                                if (oldSilentUntil > System.currentTimeMillis()) {
                                    ai.silentUntil = oldSilentUntil;
                                    ai.silentMode = true;
                                }
                                TOOL.save();
                            }
                        }

                        broadcast(groupId, Map.of("type", "message", "message", msg));
                    }

                    return;
                }
            }

            if (TOOL.isAiSilenced(ai)) continue;
            if (!TOOL.canAiSpeak(ai)) continue;
            if (!shouldAiSpeakDynamic(group, ai)) continue;

            synchronized (TOOL) {
                AiGroupChatTool.Group latest = TOOL.data().groups.get(groupId);
                if (latest == null || latest.stopped || shouldPauseByUnread(latest)) return;
            }

            int thinkTime = 500 + new Random().nextInt(3000);
            Thread.sleep(thinkTime);

            String reply = TOOL.callDeepSeek(group, ai);
            if (reply == null || reply.isBlank()) continue;

            AiGroupChatTool.Message msg = new AiGroupChatTool.Message();
            msg.id = UUID.randomUUID().toString();
            msg.senderType = "AI";
            msg.senderName = ai.name;
            msg.content = reply.trim();
            msg.createdAt = Instant.now().toString();

            synchronized (TOOL) {
                AiGroupChatTool.Group latest = TOOL.data().groups.get(groupId);
                if (latest == null || latest.stopped) return;
                latest.messages.add(msg);
                ai.speakTimes.add(System.currentTimeMillis());
                TOOL.save();
            }

            broadcast(groupId, Map.of("type", "message", "message", msg));

            int interval = 800 + new Random().nextInt(1700);
            Thread.sleep(interval);
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    // ========== 认证API ==========

    @PostMapping("/auth/register")
    public Map<String, Object> register(@RequestBody Map<String, String> req) {
        String username = safe(req.get("username"));
        String password = safe(req.get("password"));
        if (username.length() < 2 || password.length() < 3) {
            return Map.of("message", "用户名至少2位，密码至少3位");
        }
        synchronized (TOOL) {
            if (TOOL.data().users.containsKey(username)) {
                return Map.of("message", "用户已存在");
            }
            AiGroupChatTool.User user = new AiGroupChatTool.User();
            user.username = username;
            user.passwordHash = TOOL.sha256(password);
            user.token = UUID.randomUUID().toString().replace("-", "");
            TOOL.data().users.put(username, user);
            TOOL.save();
        }
        return Map.of("message", "注册成功");
    }

    @PostMapping("/auth/login")
    public Map<String, Object> login(@RequestBody Map<String, String> req) {
        String username = safe(req.get("username"));
        String password = safe(req.get("password"));
        synchronized (TOOL) {
            AiGroupChatTool.User user = TOOL.data().users.get(username);
            if (user == null) return Map.of("message", "账号或密码错误");
            boolean passwordOk = Objects.equals(user.passwordHash, TOOL.sha256(password));
            if (!passwordOk && user.password != null) {
                passwordOk = Objects.equals(user.password, password);
                if (passwordOk) {
                    user.passwordHash = TOOL.sha256(password);
                    user.password = null;
                }
            }
            if (!passwordOk) return Map.of("message", "账号或密码错误");
            user.token = UUID.randomUUID().toString().replace("-", "");
            TOOL.save();
            return Map.of("message", "登录成功", "token", user.token);
        }
    }

    // ========== 群组API ==========

    @GetMapping("/groups")
    public Object groups(@RequestHeader(value = "Authorization", required = false) String token) {
        AiGroupChatTool.User user = TOOL.findUserByToken(token);
        if (user == null) return List.of();
        List<Map<String, Object>> list = new ArrayList<>();
        synchronized (TOOL) {
            for (AiGroupChatTool.Group group : TOOL.data().groups.values()) {
                if (!Objects.equals(group.ownerUsername, user.username)) continue;
                int unread = unreadCount(group, user.username);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", group.id);
                item.put("ownerUsername", group.ownerUsername);
                item.put("topic", group.topic);
                item.put("createdAt", group.createdAt);
                item.put("stopped", group.stopped);
                item.put("aiMembers", group.aiMembers);
                item.put("messages", group.messages);
                item.put("unreadCount", unread);
                item.put("unreadText", unread > 99 ? "99+" : String.valueOf(unread));
                item.put("hasUnread", unread > 0);
                item.put("aiPausedByUnread", unread >= 99);
                // 检查是否有助手
                boolean hasAssistant = false;
                for (AiGroupChatTool.AiMember ai : group.aiMembers) {
                    if (ai instanceof AiGroupChatTool.AssistantMember) {
                        hasAssistant = true;
                        break;
                    }
                }
                item.put("hasAssistant", hasAssistant);
                list.add(item);
            }
        }
        list.sort(Comparator.comparing(g -> String.valueOf(g.get("createdAt"))));
        return list;
    }

    @PostMapping("/groups/{groupId}/read")
    public Map<String, Object> markRead(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String groupId) {
        AiGroupChatTool.User user = TOOL.findUserByToken(token);
        if (user == null) return Map.of("message", "未登录");
        synchronized (TOOL) {
            AiGroupChatTool.Group group = TOOL.data().groups.get(groupId);
            if (group == null || !Objects.equals(group.ownerUsername, user.username)) {
                return Map.of("message", "群聊不存在或无权限");
            }
            if (group.readIndexes == null) group.readIndexes = new LinkedHashMap<>();
            int total = group.messages == null ? 0 : group.messages.size();
            group.readIndexes.put(user.username, total);
            TOOL.save();
            return Map.of("message", "已读", "unreadCount", 0);
        }
    }

    @PostMapping("/groups")
    public Map<String, Object> createGroup(
            @RequestHeader(value = "Authorization", required = false) String token,
            @RequestBody Map<String, Object> req) {
        AiGroupChatTool.User user = TOOL.findUserByToken(token);
        if (user == null) return Map.of("message", "未登录");
        String topic = safe(String.valueOf(req.get("topic")));
        int memberCount;
        try {
            memberCount = Integer.parseInt(String.valueOf(req.getOrDefault("memberCount", "3")));
        } catch (Exception e) {
            memberCount = 3;
        }
        if (topic.isBlank()) return Map.of("message", "话题不能为空");
        if (memberCount < 2) return Map.of("message", "人数至少为2");
        if (memberCount > 20) return Map.of("message", "最多20人");
        AiGroupChatTool.Group group;
        synchronized (TOOL) {
            long count = TOOL.data().groups.values().stream()
                    .filter(g -> Objects.equals(g.ownerUsername, user.username)).count();
            if (count >= 10) return Map.of("message", "最多创建10个群聊");
            group = new AiGroupChatTool.Group();
            group.id = UUID.randomUUID().toString().replace("-", "");
            group.ownerUsername = user.username;
            group.topic = topic;
            group.createdAt = Instant.now().toString();
            group.stopped = false;
            int aiCount = memberCount - 1;
            for (int i = 0; i < aiCount; i++) {
                group.aiMembers.add(TOOL.randomAiMember());
            }
            AiGroupChatTool.Message sys = new AiGroupChatTool.Message();
            sys.id = UUID.randomUUID().toString();
            sys.senderType = "SYSTEM";
            sys.senderName = "系统";
            sys.content = "群聊已创建，话题是：" + topic;
            sys.createdAt = Instant.now().toString();
            group.messages.add(sys);
            if (group.readIndexes == null) group.readIndexes = new LinkedHashMap<>();
            group.readIndexes.put(user.username, group.messages.size());
            TOOL.data().groups.put(group.id, group);
            TOOL.save();
        }
        startGroupLoop(group.id);
        return Map.of("id", group.id, "message", "创建成功");
    }

    // 添加助手到群聊
    @PostMapping("/groups/{groupId}/assistant")
    public Map<String, Object> addAssistant(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String groupId) {
        AiGroupChatTool.User user = TOOL.findUserByToken(token);
        if (user == null) return Map.of("message", "未登录");

        synchronized (TOOL) {
            AiGroupChatTool.Group group = TOOL.data().groups.get(groupId);
            if (group == null || !Objects.equals(group.ownerUsername, user.username)) {
                return Map.of("message", "群聊不存在或无权限");
            }

            TOOL.addAssistantToGroup(groupId);
            return Map.of("message", "已添加AI助手", "success", true);
        }
    }

    // 呼叫助手（普通用户，需要授权）
    @PostMapping("/groups/{groupId}/assistant/call")
    public Map<String, Object> callAssistant(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String groupId,
            @RequestBody Map<String, String> req) {
        AiGroupChatTool.User user = TOOL.findUserByToken(token);
        if (user == null) return Map.of("message", "未登录");

        String question = req.get("question");
        if (question == null || question.isBlank()) {
            return Map.of("message", "问题不能为空");
        }

        synchronized (TOOL) {
            AiGroupChatTool.Group group = TOOL.data().groups.get(groupId);
            if (group == null) return Map.of("message", "群聊不存在");

            // 检查是否可以@助手
            if (TOOL.canMentionAssistant(group, user.username, "AI助手")) {
                // 已授权，直接调用
                return handleAssistantCall(group, user.username, question);
            } else if (group.ownerUsername.equals(user.username)) {
                // 群主直接调用
                return handleAssistantCall(group, user.username, question);
            } else {
                // 需要请求授权
                AiGroupChatTool.AssistantRequest request = TOOL.requestAssistantMention(
                        groupId, user.username, "AI助手", question);

                // 通知群主
                broadcast(groupId, Map.of(
                        "type", "assistant_request",
                        "requestId", request.id,
                        "requester", user.username,
                        "assistantName", "AI助手",
                        "messagePreview", question.length() > 50 ? question.substring(0, 50) + "..." : question
                ));

                return Map.of(
                        "message", "已向群主发送请求，等待授权",
                        "requestId", request.id,
                        "success", true
                );
            }
        }
    }

    private Map<String, Object> handleAssistantCall(AiGroupChatTool.Group group, String username, String question) {
        // 找到助手
        AiGroupChatTool.AssistantMember assistant = TOOL.getAssistant(group);
        if (assistant == null) {
            return Map.of("message", "群聊中没有AI助手，请联系群主添加");
        }

        // 先添加用户消息到聊天记录
        AiGroupChatTool.Message userMsg = new AiGroupChatTool.Message();
        userMsg.id = UUID.randomUUID().toString();
        userMsg.senderType = "USER";
        userMsg.senderName = username;
        userMsg.content = "@AI助手 " + question;
        userMsg.createdAt = Instant.now().toString();
        group.messages.add(userMsg);
        TOOL.save();
        broadcast(group.id, Map.of("type", "message", "message", userMsg));

        // 异步调用AI
        EXECUTOR.submit(() -> {
            try {
                String reply = TOOL.callDeepSeekAssistant(group, assistant, question);
                if (reply != null && !reply.isBlank()) {
                    AiGroupChatTool.Message msg = new AiGroupChatTool.Message();
                    msg.id = UUID.randomUUID().toString();
                    msg.senderType = "AI";
                    msg.senderName = assistant.name;
                    msg.content = reply.trim();
                    msg.createdAt = Instant.now().toString();

                    synchronized (TOOL) {
                        AiGroupChatTool.Group latest = TOOL.data().groups.get(group.id);
                        if (latest != null) {
                            latest.messages.add(msg);
                            TOOL.save();
                        }
                    }

                    broadcast(group.id, Map.of("type", "message", "message", msg));
                }
            } catch (Exception e) {
                e.printStackTrace();
                // 发送错误消息
                AiGroupChatTool.Message errMsg = new AiGroupChatTool.Message();
                errMsg.id = UUID.randomUUID().toString();
                errMsg.senderType = "SYSTEM";
                errMsg.senderName = "系统";
                errMsg.content = "AI助手暂时无法回复，请稍后再试";
                errMsg.createdAt = Instant.now().toString();

                synchronized (TOOL) {
                    AiGroupChatTool.Group latest = TOOL.data().groups.get(group.id);
                    if (latest != null) {
                        latest.messages.add(errMsg);
                        TOOL.save();
                    }
                }
                broadcast(group.id, Map.of("type", "message", "message", errMsg));
            }
        });

        return Map.of("message", "已发送给AI助手，正在思考中...", "success", true);
    }

    // 处理@助手请求（群主同意/拒绝）
    @PostMapping("/groups/{groupId}/assistant/respond")
    public Map<String, Object> respondAssistantRequest(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String groupId,
            @RequestBody Map<String, Object> req) {
        AiGroupChatTool.User user = TOOL.findUserByToken(token);
        if (user == null) return Map.of("message", "未登录");

        String requestId = (String) req.get("requestId");
        boolean approve = Boolean.TRUE.equals(req.get("approve"));

        synchronized (TOOL) {
            AiGroupChatTool.Group group = TOOL.data().groups.get(groupId);
            if (group == null || !Objects.equals(group.ownerUsername, user.username)) {
                return Map.of("message", "只有群主可以处理请求");
            }

            boolean success = TOOL.handleAssistantRequest(requestId, user.username, approve);
            if (!success) {
                return Map.of("message", "请求不存在或已处理");
            }

            // 获取请求详情以便通知
            AiGroupChatTool.AssistantRequest request = TOOL.data().assistantRequests.get(requestId);

            if (request != null) {
                broadcast(groupId, Map.of(
                        "type", "assistant_request_responded",
                        "requestId", requestId,
                        "requester", request.requesterName,
                        "approved", approve,
                        "message", approve ? "群主已授权你可以@AI助手" : "群主拒绝了你的请求"
                ));
            }

            return Map.of(
                    "message", approve ? "已授权，用户现在可以使用@AI助手了" : "已拒绝",
                    "success", true
            );
        }
    }

    // 获取待处理的@助手请求（群主）
    @GetMapping("/groups/{groupId}/assistant/pending")
    public Object getPendingRequests(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String groupId) {
        AiGroupChatTool.User user = TOOL.findUserByToken(token);
        if (user == null) return List.of();

        synchronized (TOOL) {
            AiGroupChatTool.Group group = TOOL.data().groups.get(groupId);
            if (group == null || !Objects.equals(group.ownerUsername, user.username)) {
                return List.of();
            }

            List<Map<String, Object>> requests = new ArrayList<>();
            for (AiGroupChatTool.AssistantRequest req : TOOL.getPendingAssistantRequests(groupId, user.username)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", req.id);
                item.put("requester", req.requesterName);
                item.put("assistantName", req.assistantName);
                item.put("message", req.originalMessage);
                item.put("contextPreview", req.contextPreview);
                item.put("createdAt", req.createdAt);
                requests.add(item);
            }
            return requests;
        }
    }

    // 获取群聊中的助手信息
    @GetMapping("/groups/{groupId}/assistant")
    public Object getAssistantInfo(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String groupId) {
        AiGroupChatTool.User user = TOOL.findUserByToken(token);
        if (user == null) return Map.of("message", "未登录");

        synchronized (TOOL) {
            AiGroupChatTool.Group group = TOOL.data().groups.get(groupId);
            if (group == null) return Map.of("message", "群聊不存在");

            AiGroupChatTool.AssistantMember assistant = TOOL.getAssistant(group);
            if (assistant == null) {
                boolean isOwner = group.ownerUsername != null && group.ownerUsername.equals(user.username);
                return Map.of(
                        "hasAssistant", false,
                        "canAdd", isOwner,
                        "message", isOwner ? "点击添加AI助手" : "群聊暂无AI助手"
                );
            }

            boolean canMention = TOOL.canMentionAssistant(group, user.username, assistant.name)
                    || (group.ownerUsername != null && group.ownerUsername.equals(user.username));

            return Map.of(
                    "hasAssistant", true,
                    "name", assistant.name,
                    "personality", assistant.personality,
                    "canMention", canMention,
                    "contextWindow", AiGroupChatTool.ASSISTANT_CONTEXT_WINDOW,
                    "maxTokens", AiGroupChatTool.ASSISTANT_MAX_TOKENS
            );
        }
    }

    @PostMapping("/groups/{groupId}/stop")
    public Map<String, Object> stopGroup(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String groupId) {
        AiGroupChatTool.User user = TOOL.findUserByToken(token);
        if (user == null) return Map.of("message", "未登录");
        synchronized (TOOL) {
            AiGroupChatTool.Group group = TOOL.data().groups.get(groupId);
            if (group == null || !Objects.equals(group.ownerUsername, user.username)) {
                return Map.of("message", "群聊不存在或无权限");
            }
            group.stopped = true;
            TOOL.save();
        }
        return Map.of("message", "已停止讨论");
    }

    @DeleteMapping("/groups/{groupId}")
    public Map<String, Object> deleteGroup(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String groupId) {
        AiGroupChatTool.User user = TOOL.findUserByToken(token);
        if (user == null) return Map.of("message", "未登录");
        synchronized (TOOL) {
            AiGroupChatTool.Group group = TOOL.data().groups.get(groupId);
            if (group == null || !Objects.equals(group.ownerUsername, user.username)) {
                return Map.of("message", "群聊不存在或无权限");
            }
            group.stopped = true;
            TOOL.data().groups.remove(groupId);
            TOOL.save();
        }
        broadcast(groupId, Map.of("type", "group_deleted", "message", "群聊已被解散"));
        WS_GROUP_SESSIONS.remove(groupId);
        return Map.of("message", "群聊已解散");
    }
}