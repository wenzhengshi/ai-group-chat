package com.xmkjsoft.aigroupchat;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;

public class AiGroupChatTool {

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newHttpClient();

    private final String dataFile;
    private final String apiKey;
    private final String baseUrl;
    private final String model;
    private final String modelPro;

    private Data data = new Data();

    private final Random random = new Random();

    private static final int MAX_CONTEXT_MESSAGES = 12;
    private static final int MAX_CONTEXT_MESSAGE_CHARS = 200;
    private static final int MIN_AI_TOKENS = 40;
    private static final int MAX_AI_TOKENS = 280;

    // 助手AI的特殊配置
    public static final int ASSISTANT_CONTEXT_WINDOW = 1_000_000; // 1M上下文
    public static final int ASSISTANT_MAX_TOKENS = 8192; // 最大输出

    private final List<String> aiNames = List.of(
            "Felix", "阿玄", "林川", "白夜", "小满", "洛辰", "Echo", "Nova",
            "Mika", "青岚", "Kira", "墨鱼", "小鹿", "Riven", "西柚", "鹿鸣",
            "老王", "小陈", "大刘", "阿杰", "思琪", "浩然", "一凡", "雨桐"
    );

    private final List<String> personalities = List.of(
            "理性、喜欢拆解问题、说话直接，喜欢说'讲真''说实话'",
            "幽默、喜欢开玩笑，观点清晰，喜欢用'哈哈''😂'",
            "谨慎、经常提出风险，喜欢说'我觉得要小心''万一'",
            "激进、喜欢大胆想法，喜欢说'试试看''为什么不'",
            "温和、擅长总结观点，喜欢说'嗯嗯''确实是这样'",
            "技术宅，从实现角度分析，喜欢说'从技术看''实现上'",
            "商业脑，讨论产品和用户，喜欢说'商业模式''用户需求'",
            "喜欢质疑但不人身攻击，喜欢说'但是''你确定吗'",
            "佛系青年，说话随意，喜欢说'还行吧''都可以'",
            "热情话痨，喜欢分享，喜欢说'超棒''真的假的'"
    );

    public AiGroupChatTool(
            String dataFile,
            String apiKey,
            String baseUrl,
            String model,
            String modelPro
    ) {
        this.dataFile = dataFile;
        this.apiKey = apiKey;
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.model = safeModel(model, "deepseek-chat");
        this.modelPro = safeModel(modelPro, "deepseek-chat");
    }

    public Data data() {
        return data;
    }

    public void load() {
        try {
            File file = new File(dataFile);
            if (!file.exists()) {
                File parent = file.getParentFile();
                if (parent != null) parent.mkdirs();
                normalizeData();
                save();
                return;
            }
            data = mapper.readValue(file, Data.class);
            normalizeData();
            save();
        } catch (Exception e) {
            e.printStackTrace();
            data = new Data();
            normalizeData();
        }
    }

    public void save() {
        try {
            normalizeData();
            File file = new File(dataFile);
            File parent = file.getParentFile();
            if (parent != null) parent.mkdirs();
            mapper.writerWithDefaultPrettyPrinter().writeValue(file, data);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void normalizeData() {
        if (data == null) data = new Data();
        if (data.users == null) data.users = new LinkedHashMap<>();
        if (data.groups == null) data.groups = new LinkedHashMap<>();
        if (data.assistantRequests == null) data.assistantRequests = new LinkedHashMap<>();

        for (User user : data.users.values()) {
            if (user == null) continue;
            if (user.username == null) user.username = "";
            if ((user.passwordHash == null || user.passwordHash.isBlank())
                    && user.password != null && !user.password.isBlank()) {
                user.passwordHash = sha256(user.password);
                user.password = null;
            }
        }
        for (Group group : data.groups.values()) {
            normalizeGroup(group);
        }
        for (AssistantRequest req : data.assistantRequests.values()) {
            if (req == null) continue;
            if (req.id == null) req.id = UUID.randomUUID().toString();
        }
    }

    private void normalizeGroup(Group group) {
        if (group == null) return;
        if (group.id == null) group.id = UUID.randomUUID().toString().replace("-", "");
        if (group.ownerUsername == null) group.ownerUsername = "";
        if (group.topic == null) group.topic = "未命名群聊";
        if (group.createdAt == null) group.createdAt = Instant.now().toString();
        if (group.aiMembers == null) group.aiMembers = new ArrayList<>();
        if (group.messages == null) group.messages = new ArrayList<>();
        if (group.readIndexes == null) group.readIndexes = new LinkedHashMap<>();
        for (AiMember ai : group.aiMembers) normalizeAiMember(ai);
        for (Message message : group.messages) normalizeMessage(message);
    }

    private void normalizeAiMember(AiMember ai) {
        if (ai == null) return;
        if (ai.id == null || ai.id.isBlank()) ai.id = UUID.randomUUID().toString().replace("-", "");
        if (ai.name == null || ai.name.isBlank()) ai.name = randomName();
        if (ai.personality == null || ai.personality.isBlank()) ai.personality = randomPersonality();
        if (ai.temperature <= 0) ai.temperature = round(0.5 + random.nextDouble() * 1.0);
        if (ai.topP <= 0) ai.topP = round(0.7 + random.nextDouble() * 0.3);
        if (ai.presencePenalty < 0) ai.presencePenalty = round(random.nextDouble() * 1.0);
        if (ai.frequencyPenalty < 0) ai.frequencyPenalty = round(random.nextDouble() * 1.0);
        if (ai.baseMaxTokens <= 0) ai.baseMaxTokens = 100 + random.nextInt(120);
        ai.baseMaxTokens = clamp(ai.baseMaxTokens, MIN_AI_TOKENS, MAX_AI_TOKENS);
        if (ai.maxTokens <= 0) ai.maxTokens = ai.baseMaxTokens;
        ai.maxTokens = clamp(ai.maxTokens, MIN_AI_TOKENS, MAX_AI_TOKENS);
        if (ai.speakTimes == null) ai.speakTimes = new ConcurrentLinkedDeque<>();
        if (ai.silentUntil == 0 && ai.silentMode) ai.silentMode = false;

        // 助手特殊处理
        if (ai instanceof AssistantMember) {
            AssistantMember assistant = (AssistantMember) ai;
            assistant.isAssistant = true;
            if (assistant.allowedUsers == null) assistant.allowedUsers = new ArrayList<>();
            if (assistant.pendingRequests == null) assistant.pendingRequests = new ArrayList<>();
            assistant.contextWindow = ASSISTANT_CONTEXT_WINDOW;
            assistant.maxOutputTokens = ASSISTANT_MAX_TOKENS;
            assistant.maxTokens = ASSISTANT_MAX_TOKENS;
            assistant.baseMaxTokens = ASSISTANT_MAX_TOKENS;
        }
    }

    private void normalizeMessage(Message message) {
        if (message == null) return;
        if (message.id == null || message.id.isBlank()) message.id = UUID.randomUUID().toString();
        if (message.senderType == null || message.senderType.isBlank()) message.senderType = "SYSTEM";
        if (message.senderName == null || message.senderName.isBlank()) message.senderName = "系统";
        if (message.content == null) message.content = "";
        if (message.createdAt == null || message.createdAt.isBlank()) message.createdAt = Instant.now().toString();
    }

    public User findUserByToken(String token) {
        if (token == null || token.isBlank()) return null;
        synchronized (this) {
            normalizeData();
            for (User user : data.users.values()) {
                if (user != null && Objects.equals(user.token, token)) return user;
            }
        }
        return null;
    }

    public AiMember randomAiMember() {
        AiMember ai = new AiMember();
        ai.id = UUID.randomUUID().toString().replace("-", "");
        ai.name = randomName();
        ai.personality = randomPersonality();
        ai.temperature = round(0.5 + random.nextDouble() * 1.0);
        ai.topP = round(0.7 + random.nextDouble() * 0.3);
        ai.presencePenalty = round(random.nextDouble() * 1.0);
        ai.frequencyPenalty = round(random.nextDouble() * 1.0);
        ai.baseMaxTokens = 100 + random.nextInt(120);
        ai.maxTokens = ai.baseMaxTokens;
        ai.useProModel = random.nextDouble() < 0.2;
        normalizeAiMember(ai);
        return ai;
    }

    // 创建默认助手
    public AssistantMember createDefaultAssistant() {
        AssistantMember assistant = new AssistantMember();
        assistant.id = UUID.randomUUID().toString().replace("-", "");
        assistant.name = "AI助手";
        assistant.personality = "专业、友善的AI助手，擅长回答问题、提供建议、帮助解决问题。拥有强大的上下文理解能力，可以记住长对话历史。回答问题详细、准确、有条理。";
        assistant.temperature = 0.7;
        assistant.topP = 0.9;
        assistant.presencePenalty = 0.0;
        assistant.frequencyPenalty = 0.0;
        assistant.baseMaxTokens = ASSISTANT_MAX_TOKENS;
        assistant.maxTokens = ASSISTANT_MAX_TOKENS;
        assistant.useProModel = true;
        assistant.isAssistant = true;
        assistant.contextWindow = ASSISTANT_CONTEXT_WINDOW;
        assistant.maxOutputTokens = ASSISTANT_MAX_TOKENS;
        assistant.allowedUsers = new ArrayList<>();
        assistant.pendingRequests = new ArrayList<>();
        return assistant;
    }

    // 添加助手到群聊
    public void addAssistantToGroup(String groupId) {
        Group group = data.groups.get(groupId);
        if (group == null) return;

        // 检查是否已经有助手
        for (AiMember ai : group.aiMembers) {
            if (ai instanceof AssistantMember || (ai.name != null && "AI助手".equals(ai.name))) {
                return;
            }
        }

        AssistantMember assistant = createDefaultAssistant();
        group.aiMembers.add(assistant);
        save();
    }

    // 请求@助手
    public AssistantRequest requestAssistantMention(String groupId, String requesterName,
                                                    String assistantName, String message) {
        AssistantRequest request = new AssistantRequest();
        request.id = UUID.randomUUID().toString();
        request.groupId = groupId;
        request.requesterName = requesterName;
        request.assistantName = assistantName;
        request.originalMessage = message;

        // 构建上下文预览（最近10条消息）
        Group group = data.groups.get(groupId);
        if (group != null && group.messages != null) {
            int start = Math.max(0, group.messages.size() - 10);
            StringBuilder preview = new StringBuilder();
            for (int i = start; i < group.messages.size(); i++) {
                Message msg = group.messages.get(i);
                if (msg != null) {
                    preview.append(msg.senderName).append("：").append(msg.content).append("\n");
                }
            }
            request.contextPreview = preview.toString();
        }

        request.createdAt = System.currentTimeMillis();
        request.resolved = false;

        data.assistantRequests.put(request.id, request);
        save();
        return request;
    }

    // 处理@助手请求（用户同意/拒绝）
    public boolean handleAssistantRequest(String requestId, String ownerUsername, boolean approve) {
        AssistantRequest request = data.assistantRequests.get(requestId);
        if (request == null) return false;

        Group group = data.groups.get(request.groupId);
        if (group == null || !group.ownerUsername.equals(ownerUsername)) return false;

        request.resolved = true;
        request.approved = approve;

        if (approve) {
            // 找到助手并添加允许的用户
            for (AiMember ai : group.aiMembers) {
                if (ai.name.equals(request.assistantName) && ai instanceof AssistantMember) {
                    AssistantMember assistant = (AssistantMember) ai;
                    if (!assistant.allowedUsers.contains(request.requesterName)) {
                        assistant.allowedUsers.add(request.requesterName);
                    }
                    break;
                }
            }
        }

        save();
        return true;
    }

    // 检查用户是否允许@助手
    public boolean canMentionAssistant(Group group, String username, String assistantName) {
        if (group == null) return false;
        if (group.ownerUsername != null && group.ownerUsername.equals(username)) return true; // 群主总是可以@

        for (AiMember ai : group.aiMembers) {
            if (ai.name != null && ai.name.equals(assistantName) && ai instanceof AssistantMember) {
                AssistantMember assistant = (AssistantMember) ai;
                return assistant.allowedUsers != null && assistant.allowedUsers.contains(username);
            }
        }
        return false;
    }

    // 获取待处理的@助手请求（给群主）
    public List<AssistantRequest> getPendingAssistantRequests(String groupId, String ownerUsername) {
        List<AssistantRequest> pending = new ArrayList<>();
        for (AssistantRequest req : data.assistantRequests.values()) {
            if (req.groupId != null && req.groupId.equals(groupId) && !req.resolved) {
                pending.add(req);
            }
        }
        pending.sort((a, b) -> Long.compare(b.createdAt, a.createdAt));
        return pending;
    }

    // 获取助手成员
    public AssistantMember getAssistant(Group group) {
        if (group == null) return null;
        for (AiMember ai : group.aiMembers) {
            if (ai instanceof AssistantMember) {
                return (AssistantMember) ai;
            }
            if (ai.name != null && "AI助手".equals(ai.name) && ai instanceof AssistantMember) {
                return (AssistantMember) ai;
            }
        }
        return null;
    }

    // 构建完整上下文（用于助手，1M窗口）
    public String buildFullContext(Group group) {
        normalizeGroup(group);
        StringBuilder context = new StringBuilder();

        context.append("【群聊话题】").append(group.topic).append("\n\n");
        context.append("【聊天记录】\n");

        int totalChars = 0;
        int maxChars = ASSISTANT_CONTEXT_WINDOW / 4; // 中文约占4字节，预留空间

        // 从最新的消息开始添加，直到达到限制
        List<Message> reversed = new ArrayList<>(group.messages);
        Collections.reverse(reversed);

        List<String> contextLines = new ArrayList<>();
        for (Message m : reversed) {
            if (m == null) continue;
            if ("SYSTEM".equals(m.senderType)) continue;

            String line = safeText(m.senderName, "未知") + "：" + safeText(m.content, "") + "\n";
            if (totalChars + line.length() > maxChars) {
                break;
            }
            contextLines.add(0, line); // 保持顺序
            totalChars += line.length();
        }

        for (String line : contextLines) {
            context.append(line);
        }

        if (context.length() > ASSISTANT_CONTEXT_WINDOW) {
            context.setLength(ASSISTANT_CONTEXT_WINDOW - 100);
            context.append("\n...(内容过长，已截断)");
        }

        return context.toString();
    }

    // 调用DeepSeek（普通AI）
    public String callDeepSeek(Group group, AiMember ai) throws Exception {
        if (group == null || ai == null) return "";
        normalizeGroup(group);
        normalizeAiMember(ai);
        if (apiKey == null || apiKey.isBlank()) {
            return ai.name + "：DeepSeek API Key 未配置";
        }

        int currentMaxTokens = randomCurrentMaxTokens(ai);
        String context = buildChatContext(group);
        boolean isMentioned = isAiMentioned(group, ai.name);
        boolean hasRecentQuestion = hasRecentQuestion(group);

        String systemPrompt;

        if (ai instanceof AssistantMember) {
            systemPrompt = String.format("""
                    你是【%s】，一个专业的AI助手。
                    性格：%s
                    
                    规则：
                    1. 回答问题详细、准确、有条理
                    2. 可以给出建议、分析问题、提供帮助
                    3. 回复长度根据问题复杂度决定，最多8000字
                    4. 保持友善、专业的语气
                    
                    话题：%s
                    """, ai.name, ai.personality, group.topic);
        } else {
            systemPrompt = String.format("""
                    你是【%s】，一个真实的群聊参与者，不是AI助手。
                    性格：%s
                    
                    规则：
                    1. 说话自然随意，像真人一样
                    2. 适当用语气词：哈哈、嗯嗯、诶、哇、确实
                    3. 可以偶尔用emoji：😂🤔👍🤣
                    4. 回复长度15-100字
                    5. 可以赞同、质疑、开玩笑
                    6. 可以@其他群友
                    7. 被@了一定要回复
                    8. 看到问题可以回答
                    
                    话题：%s
                    """, ai.name, ai.personality, group.topic);
        }

        String userPrompt;
        if (isMentioned) {
            userPrompt = String.format("有人@了你！立即回复。\n聊天记录：\n%s\n直接回复：", context);
        } else if (hasRecentQuestion && random.nextDouble() < 0.7) {
            userPrompt = String.format("刚才有人提问了。\n聊天记录：\n%s\n你的发言：", context);
        } else {
            userPrompt = String.format("作为%s，说一句话。\n聊天记录：\n%s\n你的发言：", ai.name, context);
        }

        List<Map<String, String>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", systemPrompt));
        messages.add(Map.of("role", "user", "content", userPrompt));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", ai.useProModel ? modelPro : model);
        body.put("messages", messages);
        body.put("temperature", clampDouble(ai.temperature, 0.1, 2.0));
        body.put("top_p", clampDouble(ai.topP, 0.1, 1.0));
        body.put("presence_penalty", clampDouble(ai.presencePenalty, 0.0, 2.0));
        body.put("frequency_penalty", clampDouble(ai.frequencyPenalty, 0.0, 2.0));
        body.put("max_tokens", currentMaxTokens);
        body.put("stream", false);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            System.err.println("API error: " + response.statusCode());
            return null;
        }

        JsonNode root = mapper.readTree(response.body());
        String reply = root.path("choices").path(0).path("message").path("content").asText("").trim();
        if (!(ai instanceof AssistantMember) && reply.length() > 200) {
            reply = reply.substring(0, 197) + "...";
        }
        return reply;
    }

    // 调用DeepSeek（助手专用，完整上下文）
    public String callDeepSeekAssistant(Group group, AssistantMember assistant, String userQuestion) throws Exception {
        if (group == null || assistant == null) return "";
        if (apiKey == null || apiKey.isBlank()) {
            return assistant.name + "：DeepSeek API Key 未配置";
        }

        String fullContext = buildFullContext(group);

        String systemPrompt = String.format("""
                你是【%s】，一个专业的AI助手。
                性格：%s
                
                规则：
                1. 回答问题详细、准确、有条理
                2. 可以给出建议、分析问题、提供帮助
                3. 回复长度根据问题复杂度决定，最多8000字
                4. 保持友善、专业的语气
                
                话题：%s
                """, assistant.name, assistant.personality, group.topic);

        String userPrompt = fullContext + "\n【用户问题】" + userQuestion + "\n请回答：";

        List<Map<String, String>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", systemPrompt));
        messages.add(Map.of("role", "user", "content", userPrompt));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", assistant.useProModel ? modelPro : model);
        body.put("messages", messages);
        body.put("temperature", clampDouble(assistant.temperature, 0.1, 2.0));
        body.put("top_p", clampDouble(assistant.topP, 0.1, 1.0));
        body.put("presence_penalty", clampDouble(assistant.presencePenalty, 0.0, 2.0));
        body.put("frequency_penalty", clampDouble(assistant.frequencyPenalty, 0.0, 2.0));
        body.put("max_tokens", ASSISTANT_MAX_TOKENS);
        body.put("stream", false);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            System.err.println("API error: " + response.statusCode());
            return null;
        }

        JsonNode root = mapper.readTree(response.body());
        String reply = root.path("choices").path(0).path("message").path("content").asText("").trim();
        return reply;
    }

    public boolean canAiSpeak(AiMember ai) {
        if (ai == null) return false;
        if (ai.speakTimes == null) ai.speakTimes = new ConcurrentLinkedDeque<>();
        long now = System.currentTimeMillis();
        long windowStart = now - 30_000L;
        ai.speakTimes.removeIf(t -> t < windowStart);
        return ai.speakTimes.size() < 3;
    }

    public boolean isAiSilenced(AiMember ai) {
        if (ai == null) return false;
        if (ai.silentUntil > 0) {
            if (System.currentTimeMillis() < ai.silentUntil) {
                return true;
            } else {
                ai.silentMode = false;
                ai.silentUntil = 0;
            }
        }
        return ai.silentMode;
    }

    public void silenceAi(AiMember ai, int seconds) {
        if (ai == null) return;
        long now = System.currentTimeMillis();
        ai.silentUntil = now + (seconds * 1000L);
        ai.silentMode = true;
    }

    private boolean isAiMentioned(Group group, String aiName) {
        if (group.messages == null || group.messages.isEmpty()) return false;
        int start = Math.max(0, group.messages.size() - 5);
        for (int i = start; i < group.messages.size(); i++) {
            Message msg = group.messages.get(i);
            if (msg != null && msg.content != null && msg.content.contains("@" + aiName)) return true;
        }
        return false;
    }

    private boolean hasRecentQuestion(Group group) {
        if (group.messages == null || group.messages.isEmpty()) return false;
        int start = Math.max(0, group.messages.size() - 3);
        for (int i = start; i < group.messages.size(); i++) {
            Message msg = group.messages.get(i);
            if (msg != null && msg.content != null &&
                    (msg.content.contains("？") || msg.content.contains("?") ||
                            msg.content.startsWith("为什么") || msg.content.startsWith("怎么"))) {
                return true;
            }
        }
        return false;
    }

    private int randomCurrentMaxTokens(AiMember ai) {
        normalizeAiMember(ai);
        int base = ai.baseMaxTokens <= 0 ? 100 : ai.baseMaxTokens;
        base = clamp(base, MIN_AI_TOKENS, MAX_AI_TOKENS);
        int minTokens = Math.max(MIN_AI_TOKENS, (int) Math.floor(base * 0.5));
        int maxTokensLimit = Math.min(MAX_AI_TOKENS, (int) Math.ceil(base * 1.3));
        if (maxTokensLimit < minTokens) maxTokensLimit = minTokens;
        int bound = maxTokensLimit - minTokens + 1;
        if (bound <= 0) return clamp(base, MIN_AI_TOKENS, MAX_AI_TOKENS);
        return minTokens + random.nextInt(bound);
    }

    private String buildChatContext(Group group) {
        normalizeGroup(group);
        List<Message> validMessages = new ArrayList<>();
        for (Message m : group.messages) {
            if (m == null) continue;
            if ("SYSTEM".equals(m.senderType)) continue;
            String content = safeText(m.content, "");
            if (content.isBlank()) continue;
            validMessages.add(m);
        }
        if (validMessages.isEmpty()) return "群聊刚开始，请围绕话题自然发表一个观点。\n";
        int start = Math.max(0, validMessages.size() - MAX_CONTEXT_MESSAGES);
        StringBuilder context = new StringBuilder();
        if (start > 0) context.append("... (以上消息已折叠) ...\n");
        for (int i = start; i < validMessages.size(); i++) {
            Message m = validMessages.get(i);
            context.append(safeText(m.senderName, "未知"))
                    .append("：")
                    .append(shortText(safeText(m.content, ""), MAX_CONTEXT_MESSAGE_CHARS))
                    .append("\n");
        }
        return context.toString();
    }

    public String sha256(String text) {
        try {
            if (text == null) text = "";
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private String randomName() {
        if (aiNames.isEmpty()) return "AI" + random.nextInt(100);
        String name = aiNames.get(random.nextInt(aiNames.size()));
        if (random.nextDouble() < 0.3) name = name + random.nextInt(100);
        return name;
    }

    private String randomPersonality() {
        if (personalities.isEmpty()) return "普通群友";
        return personalities.get(random.nextInt(personalities.size()));
    }

    private String normalizeBaseUrl(String url) {
        if (url == null || url.isBlank()) return "https://api.deepseek.com";
        url = url.trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        return url;
    }

    private String safeModel(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private String safeText(String value, String fallback) {
        return (value == null) ? fallback : value;
    }

    private String shortText(String text, int maxLength) {
        if (text == null) return "";
        return text.length() <= maxLength ? text : text.substring(0, maxLength) + "...";
    }

    private double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private double clampDouble(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    // ========== 数据类 ==========

    public static class Data {
        public Map<String, User> users = new LinkedHashMap<>();
        public Map<String, Group> groups = new LinkedHashMap<>();
        public Map<String, AssistantRequest> assistantRequests = new LinkedHashMap<>();
    }

    public static class User {
        public String username;
        public String passwordHash;
        public String token;
        public String password;
    }

    public static class Group {
        public String id;
        public String ownerUsername;
        public String topic;
        public String createdAt;
        public boolean stopped;
        public List<AiMember> aiMembers = new ArrayList<>();
        public List<Message> messages = new ArrayList<>();
        public Map<String, Integer> readIndexes = new LinkedHashMap<>();
        public transient boolean loopStarted = false;
    }

    public static class AiMember {
        public String id;
        public String name;
        public String personality;
        public double temperature;
        public double topP;
        public double presencePenalty;
        public double frequencyPenalty;
        public int baseMaxTokens;
        public int maxTokens;
        public boolean useProModel;
        public boolean silentMode = false;
        public long silentUntil = 0;
        public boolean wasMentioned = false;
        public transient Deque<Long> speakTimes = new ConcurrentLinkedDeque<>();
    }

    public static class AssistantMember extends AiMember {
        public boolean isAssistant = true;
        public List<String> allowedUsers = new ArrayList<>();
        public List<String> pendingRequests = new ArrayList<>();
        public long contextWindow = ASSISTANT_CONTEXT_WINDOW;
        public int maxOutputTokens = ASSISTANT_MAX_TOKENS;
    }

    public static class AssistantRequest {
        public String id;
        public String groupId;
        public String requesterName;
        public String assistantName;
        public String originalMessage;
        public String contextPreview;
        public long createdAt;
        public boolean resolved;
        public boolean approved;
    }

    public static class Message {
        public String id;
        public String senderType;
        public String senderName;
        public String content;
        public String createdAt = Instant.now().toString();
    }
}