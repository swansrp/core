package com.bidr.llm.agent.conversation;

import com.bidr.llm.agent.conversation.dao.entity.AgentConversationEntity;
import com.bidr.llm.agent.conversation.dao.entity.AgentConversationFolderEntity;
import com.bidr.llm.agent.conversation.dao.repository.AgentConversationFolderRepository;
import com.bidr.llm.agent.conversation.dao.repository.AgentConversationRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.*;

/**
 * Title: AgentConversationService
 * Description: agent 通用历史对话 MySQL 存储（自 ChatBiConversationService 上提，业务零绑定）——
 * 对话正文/项目落 MySQL（按人隔离），保留天数经 {@link AgentConversationRetentionProvider} SPI
 * 按 agentCode 认领制注入（无认领/非法回落 30 天）；到期不再物理删除，而是按最后修改时间
 * {@code update_at} 做筛选（置顶对话不参与时间筛选）；删除为软删 {@code status=deleted}，
 * 保留完整数据供回归分析。
 * <p>
 * 对话按统一注册中心 agentCode 归组：列表默认跨 agent 聚合（前端历史统一展示），
 * 可按 agentCode 过滤。业务恢复渲染负载走消息 {@link AgentConversationMessage#getExt()}，
 * llm 不感知其结构。
 * 写入时机：用户提问即存（{@link #appendUser}，新对话在此创建并返回 id），
 * 助手回复由业务链路收口时补写（{@link #appendAssistant}）。
 * 与轨迹存储同理：读-改-写有丢更新窗口，写路径保留 synchronized；
 * 对话是辅助链路，存储异常只记日志不打断业务主流程。
 * </p>
 *
 * @author Sharp
 * @since 2026/8/22
 */
@Slf4j
@Service
public class AgentConversationService {

    /**
     * 对话标题截断长度（字）
     */
    private static final int TITLE_MAX_CHARS = 50;

    /**
     * 单对话消息条数软上限（超出丢弃最旧，防长对话无限膨胀存储）
     */
    private static final int MAX_MESSAGES = 100;

    /**
     * 免登/无访问人时的回落标识（与轨迹存储一致）
     */
    private static final String DEFAULT_OPERATOR = "anonymous";

    /**
     * 保留天数 SPI 缺失/非法时的回落值（2026-12-02 用户拍板 10 → 30：历史对话只保留过去 30 天；
     * 宿主仍可用 {@link AgentConversationRetentionProvider} 覆盖本默认值）
     */
    private static final int DEFAULT_RETENTION_DAYS = 30;

    /** 毫秒/天换算 */
    private static final long DAY_MILLIS = 24L * 3600 * 1000;

    /** 项目名称长度上限 */
    private static final int FOLDER_NAME_MAX_CHARS = 30;

    private final AgentConversationRepository conversationRepository;

    private final AgentConversationFolderRepository folderRepository;

    private final ObjectProvider<AgentConversationRetentionProvider> retentionProvider;

    /** 会话↔对话定位台账（可为空=没有永久面关心这个对应关系） */
    private final ObjectProvider<AgentConversationLinkSink> linkProvider;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 首轮标题摘要用的同步模型通道（字段注入，不改构造器签名——既有装配与单测零感知）：
     * bean 缺席/调用失败一律静默，标题始终是「首问截断」，摘要只是锦上添花。
     */
    @Autowired(required = false)
    private ObjectProvider<ChatModel> titleModelProvider;

    /** 标题摘要引导词（通用文案，不含任何业务语义） */
    private static final String TITLE_PROMPT = "请为下面这轮问答起一个简短标题：不超过12个字，"
            + "概括主题而不是复述问题；直接输出标题本身（不要引号、书名号、序号或「标题：」之类前缀）。\n";

    /** 摘要线程池外的守护线程命名前缀（一次一轮，量小，无需池化） */
    private static final String TITLE_THREAD_PREFIX = "conversation-title-";

    public AgentConversationService(AgentConversationRepository conversationRepository,
                                    AgentConversationFolderRepository folderRepository,
                                    ObjectProvider<AgentConversationRetentionProvider> retentionProvider,
                                    ObjectProvider<AgentConversationLinkSink> linkProvider) {
        this.conversationRepository = conversationRepository;
        this.folderRepository = folderRepository;
        this.retentionProvider = retentionProvider;
        this.linkProvider = linkProvider;
    }

    /**
     * 追加用户提问（提问即存）：conversationId 为空则创建新对话（标题=首问摘要），
     * 返回实际对话 id（调用方回传前端续接）；落库失败时仍返回对话 id（仅不持久化）
     */
    public synchronized String appendUser(String agentCode, String conversationId, String operator,
                                          String content, Map<String, Object> ext) {
        AgentConversation conversation = getConversation(conversationId);
        if (conversation == null) {
            conversation = new AgentConversation();
            conversation.setConversationId(UUID.randomUUID().toString());
            conversation.setAgentCode(StringUtils.hasText(agentCode) ? agentCode.trim() : null);
            conversation.setOperator(normalizeOperator(operator));
            conversation.setTitle(truncate(content));
            conversation.setStatus(AgentConversation.STATUS_ACTIVE);
            conversation.setPinned(false);
            conversation.setCreateTime(System.currentTimeMillis());
        }
        append(conversation, message("user", content, "done", ext));
        return conversation.getConversationId();
    }

    /**
     * 追加助手回复（业务链路收口时调用）：失败/停止回复带对应状态，恢复时按状态样式展示；
     * 业务负载（如 chart-spec、问数完整 payload）经 ext 透传。
     * 返回消息标识（对话不存在时返回 null），评价时按它定位
     */
    public synchronized String appendAssistant(String conversationId, String content,
                                               String status, Map<String, Object> ext) {
        AgentConversation conversation = getConversation(conversationId);
        if (conversation == null) {
            // 对话已过期（超出保留期筛选范围）或 id 非法：放弃本轮回复，不重建（避免凭空造出无提问的对话）
            log.debug("追加助手回复时对话不存在, conversationId={}", conversationId);
            return null;
        }
        AgentConversationMessage item = message("assistant", content, status, ext);
        append(conversation, item);
        // 首轮成功收口后异步概括短标题（旁路增强，不在这个同步方法里调模型）
        maybeScheduleTitleSummary(conversation, item);
        return item.getMessageId();
    }

    /**
     * 首轮标题摘要调度（2026-12-02 用户口径「总结问答内容生成标题」进框架）：
     * 仅当本次回复是<b>成功收口</b>且标题仍是建对话时写入的「首问截断」默认值（＝尚未概括过）
     * 才起守护线程生成一次，之后标题稳定不随每轮漂移；模型通道缺席/调用失败一律静默
     * ——首问截断永远是兜底，摘要只是锦上添花。
     */
    private void maybeScheduleTitleSummary(AgentConversation conversation, AgentConversationMessage reply) {
        if (conversation == null || !StringUtils.hasText(conversation.getConversationId())
                || reply == null || !"done".equals(reply.getStatus())) {
            return;
        }
        List<AgentConversationMessage> messages = conversation.getMessages();
        if (messages == null || messages.size() < 2) {
            return;
        }
        String question = firstContentByRole(messages, "user");
        if (question == null || !isDefaultTitle(conversation.getTitle(), question)) {
            return;
        }
        String answer = StringUtils.hasText(reply.getContent()) ? reply.getContent().trim() : null;
        if (answer == null) {
            return;
        }
        // 模型通道缺席（单测/未装配 LLM 的宿主）＝不起线程，直接保留首问截断标题
        if (titleModelProvider == null || titleModelProvider.getIfAvailable() == null) {
            return;
        }
        String conversationId = conversation.getConversationId();
        Thread worker = new Thread(() -> summarizeTitle(conversationId, question, answer),
                TITLE_THREAD_PREFIX + conversationId);
        worker.setDaemon(true);
        worker.start();
    }

    /** 调模型概括标题并回写；任何异常只记 info（标题是装饰面，不阻断、不进告警射程） */
    private void summarizeTitle(String conversationId, String question, String answer) {
        try {
            ChatModel model = titleModelProvider == null ? null : titleModelProvider.getIfAvailable();
            if (model == null) {
                return;
            }
            String title = cleanTitle(model.chat(TITLE_PROMPT
                    + "问：" + clip(question, 300) + "\n答：" + clip(answer, 500)));
            if (title != null) {
                updateTitle(conversationId, title);
                log.info("历史对话标题已生成: conversationId={}, title={}", conversationId, title);
            }
        } catch (Exception e) {
            log.info("历史对话标题生成失败（保留首问截断标题）: conversationId={}, error={}",
                    conversationId, e.getMessage());
        }
    }

    /** 取指定角色的首条非空正文（问题句只认第一问，标题讲的是会话主题而非最新一轮） */
    private static String firstContentByRole(List<AgentConversationMessage> messages, String role) {
        for (AgentConversationMessage item : messages) {
            if (role.equals(item.getRole()) && StringUtils.hasText(item.getContent())) {
                return item.getContent().trim();
            }
        }
        return null;
    }

    /** 标题是否仍是建对话时的默认值（首问截断，口径同 {@link #truncate}；故为本实例方法而非静态） */
    private boolean isDefaultTitle(String title, String question) {
        return title != null && title.equals(truncate(question));
    }

    /** 单行化并截断（进提示词的问答文本用） */
    private static String clip(String text, int max) {
        String one = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        return one.length() <= max ? one : one.substring(0, max);
    }

    /** 模型输出清洗：取首行、剥包裹符号、限 24 字；清洗后为空返回 null（不改标题） */
    private static String cleanTitle(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String first = raw.trim().split("\\r?\\n", 2)[0].trim();
        first = first.replaceAll("^[\\s\"'“”‘’《》#*\\-[\\]]+", "")
                .replaceAll("[\\s\"'“”‘’《》。#*\\-\\[\\]]+$", "");
        if (!StringUtils.hasText(first)) {
            return null;
        }
        return first.length() <= 24 ? first : first.substring(0, 24);
    }

    /**
     * 会话↔对话定位广播（M14 棒2 增量）：把"这场 agent 会话对应哪条对话"交给关心它的永久台账
     * （装配单一类）。对话正文按保留期滚窗过期，而这个对应关系是要留下来的证据——永久面据此能表达
     * "当时有条对话，现在还能不能取回"。业务自管对话 id（如按文档逐场建线）时显式调本方法接同一条腿。
     * 无台账实现即静默返回；定位是复盘链路，任何异常只记日志，绝不打断对话写入
     */
    public void linkSession(String sessionId, String conversationId) {
        if (!StringUtils.hasText(sessionId) || !StringUtils.hasText(conversationId)) {
            return;
        }
        for (AgentConversationLinkSink sink : linkProvider) {
            try {
                sink.onConversationLinked(sessionId.trim(), conversationId.trim());
            } catch (Exception e) {
                log.warn("会话对话定位广播失败（不影响对话）: sink={}, session={}, error={}",
                        sink.getClass().getSimpleName(), sessionId, e.getMessage());
            }
        }
    }

    /**
     * 重写对话标题（2026-12-02 标题摘要链路）：只改标题并续期，不动消息、不改归属。
     * 对话不存在/标题空白＝no-op（过期对话不重建，避免凭空造出无提问的对话）。
     * <p>调用方负责决定「何时重写」（首轮问答收口后异步生成一次；业务侧失败静默回退首问截断）。</p>
     */
    public synchronized void updateTitle(String conversationId, String title) {
        if (!StringUtils.hasText(conversationId) || !StringUtils.hasText(title)) {
            return;
        }
        AgentConversation conversation = getConversation(conversationId);
        if (conversation == null) {
            return;
        }
        conversation.setTitle(title.trim());
        save(conversation);
    }

    /**
     * 评价助手回复（仅本人对话）：定位被评价消息（messageId 空=最后一条 assistant）→ 内嵌 rating → 保存。
     * 返回改写后的整条对话；对话过期/越权/找不到消息抛 IllegalArgumentException
     */
    public synchronized AgentConversation rateMessage(String conversationId, String messageId,
                                                      String rating, String operator) {
        AgentConversation conversation = getConversation(conversationId);
        if (conversation == null) {
            throw new IllegalArgumentException("对话不存在或已过期");
        }
        if (!conversation.getOperator().equals(StringUtils.hasText(operator) ? operator : DEFAULT_OPERATOR)) {
            throw new IllegalArgumentException("只能评价自己的对话");
        }
        boolean found = false;
        for (int i = conversation.getMessages().size() - 1; i >= 0; i--) {
            AgentConversationMessage item = conversation.getMessages().get(i);
            if (!"assistant".equals(item.getRole())) {
                continue;
            }
            if (!StringUtils.hasText(messageId) || messageId.equals(item.getMessageId())) {
                // 取消评价存 null（前端恢复回显"未评价"态）
                item.setRating(StringUtils.hasText(rating) ? rating : null);
                found = true;
                break;
            }
        }
        if (!found) {
            throw new IllegalArgumentException("未找到被评价的回答");
        }
        save(conversation);
        return conversation;
    }

    /**
     * 历史对话列表（新→旧）：默认按访问人隔离只看本人；跨 agent 聚合，agentCode 非空则过滤单 agent。
     * 列表视图不带消息明细；超出保留期筛选范围的行不出现在结果中（库内仍保留供分析）
     */
    public List<AgentConversation> listConversations(String operator, String agentCode) {
        return listConversations(operator, agentCode, false);
    }

    /**
     * 历史对话列表（发起人作用域可选）：
     * <ul>
     *     <li>allScope=false：按访问人隔离只看本人（用户场景默认）；</li>
     *     <li>allScope=true：跨发起人聚合（管理视图）——扫全部发起人索引，列表项自带 operator 供前端区分归属。
     *     管理端点专用；删除/评价仍限本人对话（服务端越权拦截不变）</li>
     * </ul>
     */
    public List<AgentConversation> listConversations(String operator, String agentCode, boolean allScope) {
        long now = System.currentTimeMillis();
        // SQL 级先用全局最大保留天数预筛（置顶始终放行），再在服务层按各 agentCode 精确筛选
        Date minUpdateAt = new Date(now - maxRetentionDays() * DAY_MILLIS);
        List<AgentConversationEntity> rows;
        try {
            rows = conversationRepository.listCandidates(normalizeOperator(operator),
                    StringUtils.hasText(agentCode) ? agentCode.trim() : null, allScope, minUpdateAt);
        } catch (Exception e) {
            log.warn("查询历史对话列表失败, operator={}, error={}", operator, e.getMessage());
            return new ArrayList<>();
        }
        if (rows == null || rows.isEmpty()) {
            return new ArrayList<>();
        }
        Map<String, Integer> retentionCache = new HashMap<>();
        List<AgentConversation> result = new ArrayList<>();
        for (AgentConversationEntity entity : rows) {
            if (entity == null || !AgentConversation.STATUS_ACTIVE.equals(entity.getStatus())) {
                continue;
            }
            if (!"1".equals(entity.getPinned()) && expired(entity, now, retentionCache)) {
                continue;
            }
            result.add(listView(entity));
        }
        // 显式按最近活跃倒序（新→旧）
        result.sort(Comparator.comparingLong((AgentConversation c) ->
                c.getUpdateTime() == null ? 0L : c.getUpdateTime()).reversed());
        return result;
    }

    public AgentConversation getConversation(String conversationId) {
        if (!StringUtils.hasText(conversationId)) {
            return null;
        }
        try {
            AgentConversationEntity entity = conversationRepository.findByConversationId(conversationId);
            if (entity == null || !AgentConversation.STATUS_ACTIVE.equals(entity.getStatus())
                    || (StringUtils.hasText(entity.getValid()) && !"1".equals(entity.getValid()))) {
                return null;
            }
            if (!"1".equals(entity.getPinned())
                    && expired(entity, System.currentTimeMillis(), new HashMap<>())) {
                return null;
            }
            return toModel(entity);
        } catch (Exception e) {
            log.warn("读取历史对话失败, conversationId={}, error={}", conversationId, e.getMessage());
            return null;
        }
    }

    /**
     * 删除对话（仅能删自己的，防横向越权）；正文+索引成员一并清理
     */
    public void deleteConversation(String conversationId, String operator) {
        AgentConversation conversation = getConversation(conversationId);
        if (conversation == null) {
            return;
        }
        if (!conversation.getOperator().equals(StringUtils.hasText(operator) ? operator : DEFAULT_OPERATOR)) {
            throw new IllegalArgumentException("只能删除自己的对话");
        }
        try {
            conversationRepository.markDeleted(conversationId);
        } catch (Exception e) {
            log.warn("删除历史对话失败, conversationId={}, error={}", conversationId, e.getMessage());
        }
    }

    /**
     * 重命名历史对话（仅本人）：只改标题；update_at 由 BasePO 审计列自动刷新
     */
    public synchronized AgentConversation renameConversation(String conversationId, String title, String operator) {
        AgentConversation conversation = requireOwned(conversationId, operator, "只能重命名自己的对话");
        String trimmed = title == null ? "" : title.trim();
        if (!StringUtils.hasText(trimmed)) {
            throw new IllegalArgumentException("标题不能为空");
        }
        conversation.setTitle(truncate(trimmed));
        save(conversation);
        return conversation;
    }

    /**
     * 置顶 / 取消置顶（仅本人）：只改个人展示态；update_at 由 BasePO 审计列自动刷新
     */
    public synchronized AgentConversation pinConversation(String conversationId, boolean pinned, String operator) {
        AgentConversation conversation = requireOwned(conversationId, operator, "只能操作自己的对话");
        conversation.setPinned(pinned);
        save(conversation);
        return conversation;
    }

    private AgentConversation requireOwned(String conversationId, String operator, String deniedMessage) {
        AgentConversation conversation = getConversation(conversationId);
        if (conversation == null) {
            throw new IllegalArgumentException("对话不存在或已过期");
        }
        if (!conversation.getOperator().equals(normalizeOperator(operator))) {
            throw new IllegalArgumentException(deniedMessage);
        }
        return conversation;
    }

    // ==================== 对话项目（文件夹） ====================

    /** 当前访问人的对话项目清单（按创建序返回；前端按项目内对话最近活跃时间排序） */
    public List<AgentConversationFolder> listFolders(String operator) {
        try {
            List<AgentConversationFolderEntity> rows = folderRepository.listActive(normalizeOperator(operator));
            List<AgentConversationFolder> result = new ArrayList<>();
            if (rows != null) {
                for (AgentConversationFolderEntity row : rows) {
                    if (row != null) {
                        result.add(toFolderModel(row));
                    }
                }
            }
            return result;
        } catch (Exception e) {
            log.warn("读取对话项目失败, operator={}, error={}", operator, e.getMessage());
            return new ArrayList<>();
        }
    }

    /** 新建项目（仅本人空间内隔离；同名拒绝） */
    public synchronized AgentConversationFolder createFolder(String name, String operator) {
        String folderName = normalizeFolderName(name);
        String op = normalizeOperator(operator);
        List<AgentConversationFolder> folders = listFolders(op);
        for (AgentConversationFolder folder : folders) {
            if (folderName.equals(folder.getName())) {
                throw new IllegalArgumentException("已存在同名项目：" + folderName);
            }
        }
        AgentConversationFolder folder = new AgentConversationFolder();
        folder.setFolderId(UUID.randomUUID().toString());
        folder.setName(folderName);
        folder.setStatus(AgentConversationFolder.STATUS_ACTIVE);
        folder.setCreateTime(System.currentTimeMillis());
        folderRepository.insertFolder(toFolderEntity(op, folder));
        return folder;
    }

    /** 重命名项目 */
    public synchronized AgentConversationFolder renameFolder(String folderId, String name, String operator) {
        String folderName = normalizeFolderName(name);
        String op = normalizeOperator(operator);
        List<AgentConversationFolder> folders = listFolders(op);
        AgentConversationFolder target = null;
        for (AgentConversationFolder folder : folders) {
            if (folderId != null && folderId.equals(folder.getFolderId())) {
                target = folder;
                continue;
            }
            if (folderName.equals(folder.getName())) {
                throw new IllegalArgumentException("已存在同名项目：" + folderName);
            }
        }
        if (target == null) {
            throw new IllegalArgumentException("项目不存在或已删除");
        }
        target.setName(folderName);
        folderRepository.updateFolder(toFolderEntity(op, target));
        return target;
    }

    /** 删除项目：软删项目本身，项目内对话移出到未分组（不删对话） */
    public synchronized void deleteFolder(String folderId, String operator) {
        if (!StringUtils.hasText(folderId)) {
            return;
        }
        String op = normalizeOperator(operator);
        AgentConversationFolderEntity target = folderRepository.findActive(op, folderId);
        if (target == null) {
            return;
        }
        folderRepository.markDeleted(op, folderId);
        conversationRepository.clearFolder(op, folderId);
    }

    /** 把对话移动到项目（folderId 空＝移出项目/未分组） */
    public synchronized AgentConversation assignConversationFolder(String conversationId, String folderId, String operator) {
        AgentConversation conversation = requireOwned(conversationId, operator, "只能操作自己的对话");
        String target = StringUtils.hasText(folderId) ? folderId.trim() : null;
        if (target != null) {
            AgentConversationFolderEntity folder = folderRepository.findActive(conversation.getOperator(), target);
            if (folder == null) {
                throw new IllegalArgumentException("项目不存在或已删除");
            }
        }
        conversation.setFolderId(target);
        save(conversation);
        return conversation;
    }

    private String normalizeFolderName(String name) {
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("项目名称不能为空");
        }
        if (trimmed.length() > FOLDER_NAME_MAX_CHARS) {
            throw new IllegalArgumentException("项目名称不能超过 " + FOLDER_NAME_MAX_CHARS + " 个字");
        }
        return trimmed;
    }

    private static String normalizeOperator(String operator) {
        return StringUtils.hasText(operator) ? operator : DEFAULT_OPERATOR;
    }

    /**
     * 追加一条消息并落库：软上限截断旧消息，update_at 随写入刷新（保留期滚动窗口）
     */
    private void append(AgentConversation conversation, AgentConversationMessage item) {
        conversation.getMessages().add(item);
        if (conversation.getMessages().size() > MAX_MESSAGES) {
            conversation.setMessages(
                    new ArrayList<>(conversation.getMessages().subList(conversation.getMessages().size() - MAX_MESSAGES,
                            conversation.getMessages().size())));
        }
        conversation.setUpdateTime(item.getTime());
        save(conversation);
    }

    /**
     * 整条对话落 MySQL（含消息 JSON、状态、置顶、项目归属与最后修改时间）；写失败只记日志不打断业务
     */
    private void save(AgentConversation conversation) {
        try {
            conversationRepository.saveConversation(toEntity(conversation));
        } catch (Exception e) {
            log.warn("保存历史对话失败, conversationId={}, error={}", conversation.getConversationId(), e.getMessage());
        }
    }

    /** 保留期判定：置顶永不因时间过期；其余按最后修改时间 update_at 与 agentCode 对应天数比较 */
    private boolean expired(AgentConversationEntity entity, long now, Map<String, Integer> retentionCache) {
        if ("1".equals(entity.getPinned())) {
            return false;
        }
        long lastUpdate = entity.getUpdateAt() == null
                ? (entity.getCreateAt() == null ? 0L : entity.getCreateAt().getTime())
                : entity.getUpdateAt().getTime();
        String agentCode = entity.getAgentCode() == null ? "" : entity.getAgentCode();
        int days = retentionCache.computeIfAbsent(agentCode, code ->
                retentionDaysFor(StringUtils.hasText(code) ? code : null));
        return lastUpdate <= now - days * DAY_MILLIS;
    }

    /** 所有认领实现给出的最大保留天数（SQL 预筛窗口；单条精确判断仍走 {@link #retentionDaysFor}） */
    private int maxRetentionDays() {
        int max = DEFAULT_RETENTION_DAYS;
        try {
            List<AgentConversationRetentionProvider> providers = retentionProvider.orderedStream()
                    .collect(java.util.stream.Collectors.toList());
            for (AgentConversationRetentionProvider provider : providers) {
                try {
                    int days = provider.retentionDays();
                    if (days > 0 && days > max) {
                        max = days;
                    }
                } catch (Exception ignored) {
                    // 与 retentionDaysFor 一致：单个实现读参失败按未给出处理
                }
            }
        } catch (Exception ignored) {
            // 无 provider 流可用时回落默认值
        }
        return max;
    }

    /**
     * 按对话归属 agentCode 解析保留天数（2026-11-27 认领制路由，台账 InkHub #79）：实现按 @Order
     * 次序出列，第一个认领该 agentCode（{@link AgentConversationRetentionProvider#appliesTo}）
     * 且给出合法天数的实现赢；认领者读参失败/非法让位下一个认领者，全部无果回落默认值。
     * 🔴 不再走 getIfAvailable 的「至多一个实现」假设——inkhub 全局窗口实现与 insight 问数实现
     * 并装时，getIfAvailable 抛 NoUniqueBeanDefinitionException 被 save 的 catch 吞掉＝
     * 对话保存静默全灭（写作刚写的稿报「已超过保留期」即此病）。
     */
    private int retentionDaysFor(String agentCode) {
        List<AgentConversationRetentionProvider> providers = retentionProvider.orderedStream()
                .collect(java.util.stream.Collectors.toList());
        for (AgentConversationRetentionProvider provider : providers) {
            try {
                if (!provider.appliesTo(agentCode)) {
                    continue;
                }
                int days = provider.retentionDays();
                if (days > 0) {
                    return days;
                }
            } catch (Exception e) {
                log.warn("读取对话保留天数失败（让位下一认领者）: provider={}, error={}",
                        provider.getClass().getSimpleName(), e.getMessage());
            }
        }
        return DEFAULT_RETENTION_DAYS;
    }

    private AgentConversationMessage message(String role, String content, String status, Map<String, Object> ext) {
        AgentConversationMessage item = new AgentConversationMessage();
        item.setRole(role);
        item.setContent(content == null ? "" : content);
        item.setStatus(StringUtils.hasText(status) ? status : "done");
        if (ext != null) {
            item.getExt().putAll(ext);
        }
        item.setTime(System.currentTimeMillis());
        item.setMessageId(UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        return item;
    }

    private AgentConversation listView(AgentConversationEntity entity) {
        AgentConversation view = new AgentConversation();
        view.setConversationId(entity.getConversationId());
        view.setAgentCode(entity.getAgentCode());
        view.setOperator(entity.getOperator());
        view.setTitle(entity.getTitle());
        view.setStatus(entity.getStatus());
        view.setPinned("1".equals(entity.getPinned()));
        view.setFolderId(entity.getFolderId());
        view.setCreateTime(millis(entity.getCreateAt()));
        view.setUpdateTime(millis(entity.getUpdateAt()));
        view.setMessageCount(entity.getMessageCount() == null ? 0 : entity.getMessageCount());
        return view;
    }

    private AgentConversationEntity toEntity(AgentConversation conversation) {
        AgentConversationEntity entity = new AgentConversationEntity();
        entity.setConversationId(conversation.getConversationId());
        entity.setAgentCode(conversation.getAgentCode());
        entity.setOperator(normalizeOperator(conversation.getOperator()));
        entity.setTitle(conversation.getTitle());
        entity.setStatus(StringUtils.hasText(conversation.getStatus())
                ? conversation.getStatus() : AgentConversation.STATUS_ACTIVE);
        entity.setPinned(Boolean.TRUE.equals(conversation.getPinned()) ? "1" : "0");
        entity.setFolderId(conversation.getFolderId());
        List<AgentConversationMessage> messages = conversation.getMessages() == null
                ? Collections.emptyList() : conversation.getMessages();
        entity.setMessageCount(messages.size());
        try {
            entity.setMessages(objectMapper.writeValueAsString(messages));
        } catch (Exception e) {
            log.warn("序列化对话消息失败, conversationId={}, error={}",
                    conversation.getConversationId(), e.getMessage());
            entity.setMessages("[]");
        }
        entity.setCreateAt(toDate(conversation.getCreateTime()));
        entity.setValid("1");
        return entity;
    }

    private AgentConversation toModel(AgentConversationEntity entity) {
        AgentConversation conversation = new AgentConversation();
        conversation.setConversationId(entity.getConversationId());
        conversation.setAgentCode(entity.getAgentCode());
        conversation.setOperator(entity.getOperator());
        conversation.setTitle(entity.getTitle());
        conversation.setStatus(entity.getStatus());
        conversation.setPinned("1".equals(entity.getPinned()));
        conversation.setFolderId(entity.getFolderId());
        conversation.setCreateTime(millis(entity.getCreateAt()));
        conversation.setUpdateTime(millis(entity.getUpdateAt()));
        conversation.setMessages(parseMessages(entity.getMessages(), entity.getConversationId()));
        conversation.setMessageCount(entity.getMessageCount() != null
                ? entity.getMessageCount() : conversation.getMessages().size());
        return conversation;
    }

    private static Long millis(Date date) {
        return date == null ? null : date.getTime();
    }

    private static Date toDate(Long millis) {
        return millis == null ? null : new Date(millis);
    }

    private List<AgentConversationMessage> parseMessages(String json, String conversationId) {
        if (!StringUtils.hasText(json)) {
            return new ArrayList<>();
        }
        try {
            List<AgentConversationMessage> list = objectMapper.readValue(json,
                    new TypeReference<List<AgentConversationMessage>>() { });
            return list == null ? new ArrayList<>() : new ArrayList<>(list);
        } catch (Exception e) {
            log.warn("反序列化对话消息失败, conversationId={}, error={}", conversationId, e.getMessage());
            return new ArrayList<>();
        }
    }

    private AgentConversationFolder toFolderModel(AgentConversationFolderEntity entity) {
        AgentConversationFolder folder = new AgentConversationFolder();
        folder.setFolderId(entity.getFolderId());
        folder.setName(entity.getName());
        folder.setStatus(entity.getStatus());
        folder.setCreateTime(millis(entity.getCreateAt()));
        return folder;
    }

    private AgentConversationFolderEntity toFolderEntity(String operator, AgentConversationFolder folder) {
        AgentConversationFolderEntity entity = new AgentConversationFolderEntity();
        entity.setFolderId(folder.getFolderId());
        entity.setOperator(normalizeOperator(operator));
        entity.setName(folder.getName());
        entity.setStatus(StringUtils.hasText(folder.getStatus())
                ? folder.getStatus() : AgentConversationFolder.STATUS_ACTIVE);
        entity.setCreateAt(toDate(folder.getCreateTime()));
        entity.setValid("1");
        return entity;
    }

    private String truncate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= TITLE_MAX_CHARS ? text : text.substring(0, TITLE_MAX_CHARS) + "…";
    }
}
