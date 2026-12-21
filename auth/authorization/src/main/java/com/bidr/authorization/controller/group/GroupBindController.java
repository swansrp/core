package com.bidr.authorization.controller.group;

import com.bidr.authorization.annotation.auth.Auth;
import com.bidr.authorization.annotation.auth.AuthLogin;
import com.bidr.authorization.authz.GroupBindWriteHook;
import com.bidr.authorization.dao.entity.AcGroupBind;
import com.bidr.authorization.dao.repository.AcGroupBindService;
import com.bidr.authorization.holder.AccountContext;
import com.bidr.kernel.config.response.Resp;
import com.bidr.kernel.utils.FuncUtil;
import com.bidr.kernel.utils.JsonUtil;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.*;

import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 用户组通用绑定关系控制器
 * <p>
 * 通过 bindType（query 参数）区分不同绑定场景，一套接口覆盖所有
 * 「用户组 + 字典项/业务id + 可选属性」的绑定需求。
 * <p>
 * 与字典完全解耦：后端只存取 groupId + bindType + attachValue + extraData(JSON)，
 * 字典项 label 的翻译由前端用本地字典补全。
 * <p>
 * Controller 仅负责输入校验、调用 Service、输出格式化；事务与业务逻辑下沉到
 * {@link AcGroupBindService}（因 Resp.notice 本质是抛异常返回，Controller 上的
 * @Transactional 无法保证事务正常提交回滚）。
 * <p>
 * 🔴 写腿扩展缝（2026-12-21）：replace/bind-info 两条写腿此前仅登录闸，而 bindType
 * 命名空间由各业务系统占用、框架不持业务语义——框架侧无法写死「谁能写哪个 bindType」。
 * 现以 {@link GroupBindWriteHook} SPI 开缝（{@code ObjectProvider} 可选注入，缺省 no-op
 * ＝现行为零变化；多实现逐个触发、任一抛 RuntimeException 即非零码拒绝、零落库），
 * 宿主系统以 Spring bean 声明自己命名空间的写策略。🔴 钩子只拦通用 HTTP 通道，不拦
 * {@code AcGroupBindService}（共享原语，业务内部正当调用不应被通道策略误伤）。
 * 读腿维持登录闸（/my 显式 AuthLogin 同语义）。
 *
 * @author sharp
 * @since 2026/07/18
 */
@Api(tags = "用户组 - 通用绑定管理")
@RequiredArgsConstructor
@RestController
@RequestMapping(value = "/web/group/bind")
public class GroupBindController {

    private final AcGroupBindService acGroupBindService;

    /** 绑定写腿扩展缝（可选注入：无实现＝零行为变化；多实现并存逐个触发） */
    private final ObjectProvider<GroupBindWriteHook> writeHooks;

    /**
     * 获取已绑定列表
     * <p>
     * 返回值为扁平结构 [{value, ...extraData 展开字段}]，
     * 前端可据此直接访问 readOnly 等属性，label 由前端用本地字典匹配补全。
     *
     * @param entityId 用户组id
     * @param bindType 绑定类型
     */
    @ApiOperation(value = "获取已绑定(列表)")
    @RequestMapping(value = "/bind/list", method = RequestMethod.GET)
    public List<Map<String, Object>> getBindList(
            @RequestParam @NotNull(message = "未提供实体id") Object entityId,
            @RequestParam @NotBlank(message = "未提供绑定类型") String bindType) {
        List<AcGroupBind> bindList = acGroupBindService.listBind(entityId, bindType);
        if (FuncUtil.isEmpty(bindList)) {
            return new ArrayList<>();
        }
        return bindList.stream()
                .map(this::flatten)
                .collect(Collectors.toList());
    }

    /**
     * 查看单条绑定信息
     *
     * @param entityId 用户组id
     * @param attachId 绑定目标值
     * @param bindType 绑定类型
     */
    @ApiOperation(value = "查看绑定信息")
    @RequestMapping(value = "/bind/info", method = RequestMethod.GET)
    public Map<String, Object> getBindInfo(
            @RequestParam @NotNull(message = "未提供实体id") Object entityId,
            @RequestParam @NotNull(message = "未提供绑定目标") Object attachId,
            @RequestParam @NotBlank(message = "未提供绑定类型") String bindType) {
        AcGroupBind bind = acGroupBindService.getOneBind(entityId, attachId, bindType);
        if (bind == null) {
            return null;
        }
        return flatten(bind);
    }

    /**
     * 替换绑定（按 groupId + bindType 维度做全量替换）
     * <p>
     * 以 (groupId, bindType) 为作用域：新列表中存在但旧库没有的 → 新增；
     * 旧库存在但新列表没有的 → 删除；交集保持不变（extraData 不变）。
     *
     * @param entityId     用户组id
     * @param bindType     绑定类型
     * @param attachValues 绑定目标值列表
     */
    @ApiOperation(value = "替换绑定")
    @RequestMapping(value = "/replace", method = RequestMethod.POST)
    public void replace(
            @RequestParam @NotNull(message = "未提供实体id") Object entityId,
            @RequestParam @NotBlank(message = "未提供绑定类型") String bindType,
            @RequestBody(required = false) List<Object> attachValues) {
        writeHooks.stream().forEach(h -> h.beforeReplace(entityId, bindType, attachValues));
        acGroupBindService.replace(entityId, bindType, attachValues);
        Resp.notice("替换成功");
    }

    /**
     * 修改绑定信息（更新 extraData）
     * <p>
     * 若绑定关系不存在，会先创建（upsert 语义）。
     * data 中的字段会整体覆盖 extra_data（非合并），以避免历史脏字段残留。
     *
     * @param entityId 用户组id
     * @param attachId 绑定目标值
     * @param bindType 绑定类型
     * @param data     绑定属性对象（将序列化为 JSON 存入 extra_data）
     */
    @ApiOperation(value = "修改绑定信息")
    @RequestMapping(value = "/bind/info", method = RequestMethod.POST)
    public void updateBindInfo(
            @RequestParam @NotNull(message = "未提供实体id") Object entityId,
            @RequestParam @NotNull(message = "未提供绑定目标") Object attachId,
            @RequestParam @NotBlank(message = "未提供绑定类型") String bindType,
            @RequestBody(required = false) Object data) {
        String extraJson = data == null ? null : JsonUtil.toJson(data);
        writeHooks.stream().forEach(h -> h.beforeUpdateInfo(entityId, attachId, bindType, extraJson));
        acGroupBindService.upsertBindInfo(entityId, attachId, bindType, extraJson);
        Resp.notice("修改信息成功");
    }

    /**
     * 查询当前登录用户在指定 groupType + bindType 下的绑定 attachValue 列表
     * <p>
     * 按用户的数据权限范围（dataScope）递归展开：
     * <ul>
     *   <li>ALL：该 groupType 下所有组的绑定</li>
     *   <li>SUBORDINATE：本组 + 递归子组</li>
     *   <li>其他：仅本组</li>
     * </ul>
     * 结果去重。用户取当前登录用户（AccountContext），不允许查别人。
     *
     * @param groupType 用户组类型（ac_group.type）
     * @param bindType  绑定类型（ac_group_bind.bind_type）
     * @return 去重后的 attachValue 列表
     */
    @ApiOperation(value = "查询当前用户权限范围内的绑定值")
    @Auth(AuthLogin.class)
    @RequestMapping(value = "/my", method = RequestMethod.GET)
    public List<String> getMyBindValues(
            @RequestParam @NotBlank(message = "未提供用户组类型") String groupType,
            @RequestParam @NotBlank(message = "未提供绑定类型") String bindType) {
        Long userId = AccountContext.getUserId();
        return acGroupBindService.listAttachValuesByDataScope(userId, groupType, bindType);
    }

// ==================== 内部方法（仅输出格式化，不涉及数据访问） ====================

    /**
     * 将绑定记录扁平化为前端友好的结构：
     * {value: attachValue, ...extraData 解析后的字段}
     * <p>
     * extraData 解析失败时只返回 value，不抛异常。
     */
    private Map<String, Object> flatten(AcGroupBind bind) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("value", bind.getAttachValue());
        if (FuncUtil.isNotEmpty(bind.getExtraData())) {
            try {
                Map<String, Object> extra = JsonUtil.readJson(bind.getExtraData(), Map.class, String.class, Object.class);
                if (extra != null) {
                    result.putAll(extra);
                }
            } catch (Exception ignored) {
                // extraData 解析失败，仅返回 value
            }
        }
        return result;
    }
}
