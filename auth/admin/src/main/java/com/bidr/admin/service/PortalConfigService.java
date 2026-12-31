package com.bidr.admin.service;

import com.alibaba.excel.annotation.ExcelProperty;
import com.bidr.admin.constant.dict.PortalFieldDict;
import com.bidr.admin.constant.token.PortalTokenItem;
import com.bidr.admin.controller.inf.PortalSqlInf;
import com.bidr.admin.dao.entity.SysPortal;
import com.bidr.admin.dao.entity.SysPortalAssociate;
import com.bidr.admin.dao.entity.SysPortalColumn;
import com.bidr.admin.dao.repository.SysPortalAssociateService;
import com.bidr.admin.dao.repository.SysPortalColumnService;
import com.bidr.admin.dao.repository.SysPortalService;
import com.bidr.admin.holder.PortalConfigContext;
import com.bidr.admin.vo.PortalReq;
import com.bidr.admin.vo.PortalWithColumnsRes;
import com.bidr.authorization.bo.role.RoleInfo;
import com.bidr.authorization.constants.token.TokenItem;
import com.bidr.authorization.dao.entity.AcRole;
import com.bidr.authorization.dao.repository.AcRoleService;
import com.bidr.authorization.service.login.LoginFillTokenInf;
import com.bidr.authorization.service.token.TokenService;
import com.bidr.authorization.vo.login.LoginRes;
import com.bidr.kernel.common.convert.Convert;
import com.bidr.kernel.config.anno.portal.*;
import com.bidr.kernel.config.response.BindRepo;
import com.bidr.kernel.constant.CommonConst;
import com.bidr.kernel.constant.dict.MetaDict;
import com.bidr.kernel.constant.dict.MetaTreeDict;
import com.bidr.kernel.constant.dict.portal.PortalSortDict;
import com.bidr.kernel.constant.err.ErrCodeSys;
import com.bidr.kernel.controller.inf.AdminControllerInf;
import com.bidr.kernel.controller.inf.base.AdminBaseQueryControllerInf;
import com.bidr.kernel.controller.inf.statistic.AdminStatisticPivotInf;
import com.bidr.kernel.controller.inf.statistic.AdminStatisticSummaryInf;
import com.bidr.kernel.utils.*;
import com.bidr.kernel.validate.Validator;
import com.bidr.kernel.vo.common.IdReqVO;
import com.bidr.kernel.vo.common.KeyValueResVO;
import com.bidr.kernel.vo.portal.AdvancedQueryReq;
import com.bidr.kernel.vo.portal.PortalQuerySqlRes;
import com.bidr.kernel.vo.portal.QueryConditionReq;
import com.bidr.kernel.vo.portal.SortVO;
import com.bidr.kernel.vo.portal.statistic.AdvancedPivotReq;
import com.bidr.kernel.vo.portal.statistic.AdvancedSummaryReq;
import com.bidr.kernel.vo.portal.statistic.GeneralSummaryReq;
import com.bidr.platform.config.portal.AdminPortal;
import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.reflections.Reflections;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.PostConstruct;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Title: PortalConfigService
 * Description: Copyright: Copyright (c) 2023
 *
 * @author Sharp
 * @since 2023/11/22 09:11
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PortalConfigService implements LoginFillTokenInf {
    public static final Long DEFAULT_CONFIG_ROLE_ID = 0L;
    private static final Map<Class<?>, PortalFieldDict> FIELD_MAP = new HashMap<>();
    private static final Map<Long, String> ROLE_BIND_PORTAL_MAP = new HashMap<>();
    /**
     * 显示名称长度上限，与 sys_portal / sys_portal_column 的 display_name varchar(50) 对齐
     */
    private static final int DISPLAY_NAME_MAX_LEN = 50;
    /**
     * 主标题与补充说明的分隔符：注解文案常写成「名称:枚举清单」「名称(字典XXX)」，表头只要主标题
     */
    private static final char[] DISPLAY_NAME_BREAK_CHARS = {'(', '（', '[', '【', ':', '：', ';', '；', ',', '，'};

    static {
        FIELD_MAP.put(Boolean.class, PortalFieldDict.BOOLEAN);
        FIELD_MAP.put(String.class, PortalFieldDict.STRING);
        FIELD_MAP.put(Date.class, PortalFieldDict.DATE);
        FIELD_MAP.put(LocalDateTime.class, PortalFieldDict.DATE);
        FIELD_MAP.put(Integer.class, PortalFieldDict.NUMBER);
        FIELD_MAP.put(BigDecimal.class, PortalFieldDict.NUMBER);
        FIELD_MAP.put(Long.class, PortalFieldDict.NUMBER);
        FIELD_MAP.put(Double.class, PortalFieldDict.NUMBER);
        ROLE_BIND_PORTAL_MAP.put(DEFAULT_CONFIG_ROLE_ID, "默认配置");
    }

    private final ApplicationContext applicationContext;
    private final SysPortalService sysPortalService;
    private final SysPortalColumnService sysPortalColumnService;
    private final SysPortalAssociateService sysPortalAssociateService;
    private final TokenService tokenService;
    private final AcRoleService acRoleService;
    private final PortalService portalService;

    @Value("${my.base-package}")
    private String basePackage;

    @PostConstruct
    @Transactional(rollbackFor = Exception.class)
    public void init() {
        Reflections reflections = PackageScanUtil.reflections(basePackage);
        Set<Class<?>> portalControllerList = reflections.getTypesAnnotatedWith(AdminPortal.class);
        Map<Class<?>, Collection<Field>> map;
        if (FuncUtil.isNotEmpty(portalControllerList)) {
            map = new LinkedHashMap<>(portalControllerList.size());
            TreeSet<Class<?>> portalControllerSet = new TreeSet<>(
                    (o1, o2) -> StringUtils.compare(o1.getName(), o2.getName()));
            portalControllerSet.addAll(portalControllerList);
            for (Class<?> portalControllerClass : portalControllerSet) {
                Profile profileAnno = portalControllerClass.getAnnotation(Profile.class);
                if (FuncUtil.isNotEmpty(profileAnno)) {
                    if (!new HashSet<>(Arrays.asList(profileAnno.value())).containsAll(
                            Arrays.asList(applicationContext.getEnvironment().getActiveProfiles()))) {
                        continue;
                    }
                }
                if (AdminControllerInf.class.isAssignableFrom(portalControllerClass)) {
                    Class<?> entityClass = ReflectionUtil.getSuperClassGenericType(portalControllerClass, 0);
                    Class<?> voClass = ReflectionUtil.getSuperClassGenericType(portalControllerClass, 1);
                    if (FuncUtil.isNotEmpty(entityClass) && FuncUtil.isNotEmpty(voClass)) {
                        map.put(portalControllerClass, getFields(voClass));
                    }
                }
            }
            refreshPortalConfig(map);
        }

    }

    private List<Field> getFields(Class<?> clazz) {
        Collection<Field> fields = ReflectionUtil.reflectToLinkedMap(ReflectionUtil.getFields(clazz), Field::getName)
                .values();
        return fields.stream().filter(field -> {
            JsonIgnore annotation = field.getAnnotation(JsonIgnore.class);
            return annotation == null;
        }).collect(Collectors.toList());
    }

    private void refreshPortalConfig(Map<Class<?>, Collection<Field>> map) {
        Set<String> portalSet = new HashSet<>();
        Map<String, Class<?>> controllerMap = new HashMap<>(map.size());
        map.keySet().forEach((key) -> controllerMap.put(StringUtil.firstLowerCamelCase(key.getSimpleName()), key));
        Map<Long, AcRole> roleCachedMap = new HashMap<>();
        for (Map.Entry<Class<?>, Collection<Field>> entry : map.entrySet()) {
            SysPortal sysPortal = buildSysPortal(entry.getKey());
            Validator.assertTrue(portalSet.add(sysPortal.getName()), ErrCodeSys.SYS_ERR_MSG,
                    sysPortal.getName() + "portalId重复");
            List<SysPortal> portalList = sysPortalService.getByBeanName(sysPortal.getBean(), sysPortal.getName());
            if (FuncUtil.isEmpty(portalList)) {
                cleanInvalidPortalConfig(sysPortal.getName());
                sysPortalService.insert(sysPortal);
                portalList.add(sysPortal);
            }
            for (SysPortal portal : portalList) {
                if (FuncUtil.isNotEmpty(entry.getValue())) {
                    refreshPortalColumn(entry.getValue(), portal, portal.getRoleId());
                    if (!ROLE_BIND_PORTAL_MAP.containsKey(portal.getRoleId())) {
                        if (!roleCachedMap.containsKey(portal.getRoleId())) {
                            AcRole role = acRoleService.selectById(portal.getRoleId());
                            roleCachedMap.put(portal.getRoleId(), role);
                        }
                        AcRole role = roleCachedMap.get(portal.getRoleId());
                        if (FuncUtil.isNotEmpty(role)) {
                            ROLE_BIND_PORTAL_MAP.put(portal.getRoleId(), role.getRoleName());
                        }
                    }
                }
            }
        }
    }

    private SysPortal buildSysPortal(Class<?> controllerClass) {
        Class<?> entityClass = ReflectionUtil.getSuperClassGenericType(controllerClass, 0);
        AdminPortal adminPortal = controllerClass.getAnnotation(AdminPortal.class);
        Api api = controllerClass.getAnnotation(Api.class);
        ApiModel apiModel = entityClass.getAnnotation(ApiModel.class);
        SysPortal portal = new SysPortal();
        RestController restController = controllerClass.getAnnotation(RestController.class);
        if (FuncUtil.isNotEmpty(restController) && FuncUtil.isNotEmpty(restController.value())) {
            portal.setBean(restController.value());
        } else {
            portal.setBean(StringUtil.firstLowerCamelCase(controllerClass.getSimpleName()));
        }
        if (FuncUtil.isNotEmpty(adminPortal.value())) {
            portal.setName(adminPortal.value());
        } else {
            portal.setName(entityClass.getSimpleName());
        }
        if (FuncUtil.isNotEmpty(api)) {
            if (FuncUtil.isNotEmpty(api.tags()) && FuncUtil.isNotEmpty(api.tags()[0])) {
                portal.setDisplayName(api.tags()[0]);
            } else if (FuncUtil.isNotEmpty(api.value())) {
                portal.setDisplayName(api.value());
            }
        } else {
            if (FuncUtil.isNotEmpty(apiModel)) {
                portal.setDisplayName(apiModel.description());
            } else {
                portal.setDisplayName(entityClass.getSimpleName());
            }
        }
        portal.setDisplayName(normalizeDisplayName(portal.getDisplayName() + "(默认)"));
        RequestMapping requestMapping = controllerClass.getAnnotation(RequestMapping.class);
        if (FuncUtil.isNotEmpty(requestMapping)) {
            if (FuncUtil.isNotEmpty(requestMapping.value())) {
                portal.setUrl(parseUrl(requestMapping.value()[0]));
            } else if (FuncUtil.isNotEmpty(requestMapping.path())) {
                portal.setUrl(parseUrl(requestMapping.path()[0]));
            }
        } else {
            portal.setUrl(entityClass.getSimpleName());
        }
        portal.setRoleId(DEFAULT_CONFIG_ROLE_ID);
        portal.setAdvanced(CommonConst.YES);
        portal.setIdColumn("auto_uuid_row_key");
        return portal;
    }

    private void cleanInvalidPortalConfig(String name) {
        SysPortal portal = sysPortalService.getByName(name, DEFAULT_CONFIG_ROLE_ID);
        if (FuncUtil.isNotEmpty(portal)) {
            // 仅删除ENTITY类型的配置，保留MATRIX和DATASET类型（动态创建的表）
            if (FuncUtil.isEmpty(portal.getDataMode())) {
                portalService.deletePortalConfig(new IdReqVO(portal.getName()));
            }
        }
    }

    private void refreshPortalColumn(Collection<Field> fields, SysPortal portal, Long roleId) {
        int order = 0;
        List<SysPortalColumn> columnList = sysPortalColumnService.getPropertyListByPortalId(portal.getId(), roleId);
        Map<String, SysPortalColumn> columnMap = ReflectionUtil.reflectToMap(columnList, SysPortalColumn::getProperty);
        Set<String> propertyListSaved = new HashSet<>();
        for (Field field : fields) {
            if (!columnMap.containsKey(field.getName())) {
                SysPortalColumn column = buildSysPortalColumn(portal, order, field, roleId);
                sysPortalColumnService.insert(column);
                sysPortalService.updateById(portal);
            } else {
                propertyListSaved.add(field.getName());
            }
            order++;
        }
        if (FuncUtil.isNotEmpty(propertyListSaved)) {
            for (String field : propertyListSaved) {
                columnMap.remove(field);
            }
            sysPortalColumnService.removeByIds(
                    ReflectionUtil.getFieldList(columnMap.values(), SysPortalColumn::getId));
        }
    }

    private String parseUrl(String url) {
        return url.replace("/web/", "");
    }

    public SysPortalColumn buildSysPortalColumn(SysPortal portal, int order, Field field, Long roleId) {
        SysPortalColumn column = new SysPortalColumn();
        column.setPortalId(portal.getId());
        column.setProperty(field.getName());
        column.setDisplayOrder(order);
        handleDisplayName(field, column);
        PortalFieldDict portalFieldDict = FIELD_MAP.getOrDefault(field.getType(), PortalFieldDict.STRING);
        column.setFieldType(portalFieldDict.getValue());
        handlePortalField(portal, field, column);
        handlePortalEntityField(portal, field, column);
        // handlePortalDynamicColumnField(portal, field, column);
        handlePortalNoFilterField(field, column);
        handlePortalSortField(field, column);
        handlePortalDisplayOnlyField(field, column);
        handlePortalDisplayNoneField(field, column);
        handleGroupDisplayField(field, column);
        handleConvertField(field, column);
        handleBindField(field, column);
        handlePortalDictField(field, column);
        handlePortalMoneyField(field, column);
        handlePortalPercentField(field, column);
        handlePortalImageField(field, column);
        handlePortalAudioField(field, column);
        handlePortalTextAreaField(field, column);
        handlePortalDisableField(field, column);
        handlePortalEditAbleField(field, column);
        handlePortalLargeField(field, column);
        column.setRoleId(roleId);
        return column;
    }

    private void handleDisplayName(Field field, SysPortalColumn column) {
        column.setDisplayName(field.getName());
        ApiModelProperty apiModelProperty = field.getAnnotation(ApiModelProperty.class);
        if (FuncUtil.isNotEmpty(apiModelProperty)) {
            column.setDisplayName(apiModelProperty.value());
        }
        ExcelProperty excelProperty = field.getAnnotation(ExcelProperty.class);
        if (FuncUtil.isNotEmpty(excelProperty)) {
            column.setDisplayName(excelProperty.value()[0]);
        }
        column.setDisplayName(normalizeDisplayName(column.getDisplayName()));
    }

    /**
     * 显示名称归一化：不超列宽时原样返回（存量文案行为不变）；超宽说明注解文案带了枚举/字典清单，
     * 只保留主标题，主标题仍超宽则按列宽硬截断。
     * <p>
     * 为什么必须在写入侧收敛而不是放宽列宽：本方法是 {@link #init()} 启动同步的一部分，
     * 文案长度不可控（VO 的 @ApiModelProperty 要兼顾接口文档），一旦超出 display_name 列宽就抛
     * Data truncation -&gt; @PostConstruct 失败 -&gt; 整个应用启动失败（2026-09-13 生产停约 15 分钟）。
     * 表头显示名 50 字已足够，长度上限由框架自己保证，与业务注解写法无关。
     */
    private static String normalizeDisplayName(String displayName) {
        if (FuncUtil.isEmpty(displayName) || displayName.length() <= DISPLAY_NAME_MAX_LEN) {
            return displayName;
        }
        String name = displayName;
        int cut = -1;
        for (char breakChar : DISPLAY_NAME_BREAK_CHARS) {
            int index = name.indexOf(breakChar);
            if (index >= 0 && (cut < 0 || index < cut)) {
                cut = index;
            }
        }
        if (cut > 0) {
            name = name.substring(0, cut).trim();
        }
        if (name.length() > DISPLAY_NAME_MAX_LEN) {
            name = name.substring(0, DISPLAY_NAME_MAX_LEN);
        }
        return name;
    }

    private void handlePortalField(SysPortal portal, Field field, SysPortalColumn column) {
        if (PortalAnnotationUtil.has(field, com.bidr.admin.config.PortalIdField.class)) {
            portal.setIdColumn(field.getName());
            column.setShow(CommonConst.NO);
            column.setDetailShow(CommonConst.NO);
            column.setAddShow(CommonConst.NO);
            column.setEditShow(CommonConst.NO);
        }
        if (PortalAnnotationUtil.has(field, com.bidr.admin.config.PortalNameField.class)) {
            portal.setNameColumn(field.getName());
            column.setWidth(0);
        }
        if (PortalAnnotationUtil.has(field, com.bidr.admin.config.PortalImportField.class)) {
            portal.setImportAble(CommonConst.YES);
        }
        if (PortalAnnotationUtil.has(field, com.bidr.admin.config.PortalPidField.class)) {
            portal.setPidColumn(field.getName());
            column.setShow(CommonConst.NO);
            column.setDetailShow(CommonConst.NO);
            column.setAddShow(CommonConst.NO);
            column.setEditShow(CommonConst.NO);
        }
        if (PortalAnnotationUtil.has(field, com.bidr.admin.config.PortalOrderField.class)) {
            portal.setOrderColumn(field.getName());
            portal.setDefaultSort(JsonUtil.toJson(Collections.singletonList(
                    new SortVO(field.getName(), PortalSortDict.ASC.getValue()))));
            column.setShow(CommonConst.NO);
            column.setDetailShow(CommonConst.NO);
            column.setAddShow(CommonConst.NO);
            column.setEditShow(CommonConst.NO);
        }
    }

    private void handlePortalEntityField(SysPortal portal, Field field, SysPortalColumn column) {
        PortalEntityField entityField = PortalAnnotationUtil.fetch(field,
                com.bidr.admin.config.PortalEntityField.class);
        if (FuncUtil.isNotEmpty(entityField)) {
            if (FuncUtil.isNotEmpty(entityField.joinField())) {
                column.setFieldType(PortalFieldDict.ENTITY.getValue());
                column.setReference(entityField.entity().getSimpleName());
                column.setDbField(entityField.joinField());
                column.setEntityField(FuncUtil.isNotEmpty(entityField.entityField())
                        ? entityField.entityField() : entityField.field());
                column.setEditShow(CommonConst.YES);
                column.setAddShow(CommonConst.YES);
            } else {
                column.setEditShow(CommonConst.NO);
                column.setAddShow(CommonConst.NO);
            }
            if (entityField.aggregation()) {
                if (StringUtil.convertSwitch(portal.getAdvanced())) {
                    portal.setAdvanced(StringUtil.convertSwitch(false));
                    sysPortalService.updateById(portal);
                }
            }
        }
    }

    private void handlePortalNoFilterField(Field field, SysPortalColumn column) {
        PortalNoFilterField portalNoFilterField = PortalAnnotationUtil.fetch(field,
                com.bidr.admin.config.PortalNoFilterField.class);
        if (FuncUtil.isNotEmpty(portalNoFilterField)) {
            column.setFilterAble(CommonConst.NO);
        } else {
            column.setFilterAble(CommonConst.YES);
        }
    }

    /**
     * 排序默认开：列配置正源是 VO 声明，不排序须用 {@link PortalNoSortField} 显式关闭；
     * {@link PortalSortField} 保留为显式声明（与默认同值，兼容存量写法）。
     */
    private void handlePortalSortField(Field field, SysPortalColumn column) {
        if (PortalAnnotationUtil.has(field, com.bidr.admin.config.PortalNoSortField.class)) {
            column.setSortAble(CommonConst.NO);
        } else {
            column.setSortAble(CommonConst.YES);
        }
    }

    private void handlePortalDisplayOnlyField(Field field, SysPortalColumn column) {
        PortalDisplayOnlyField portalDisplayOnlyField = PortalAnnotationUtil.fetch(field,
                com.bidr.admin.config.PortalDisplayOnlyField.class);
        if (FuncUtil.isNotEmpty(portalDisplayOnlyField)) {
            column.setShow(portalDisplayOnlyField.table());
            column.setDetailShow(portalDisplayOnlyField.detail());
            column.setAddShow(CommonConst.NO);
            column.setEditShow(CommonConst.NO);
        }
    }

    private void handlePortalDisplayNoneField(Field field, SysPortalColumn column) {
        PortalDisplayNoneField portalDisplayNoneField = PortalAnnotationUtil.fetch(field,
                com.bidr.admin.config.PortalDisplayNoneField.class);
        if (FuncUtil.isNotEmpty(portalDisplayNoneField)) {
            column.setShow(CommonConst.NO);
            column.setDetailShow(CommonConst.NO);
            column.setAddShow(CommonConst.NO);
            column.setEditShow(CommonConst.NO);
        }
    }

    private void handleGroupDisplayField(Field field, SysPortalColumn column) {
        PortalGroupDisplayField portalGroupDisplayField = PortalAnnotationUtil.fetch(field,
                com.bidr.admin.config.PortalGroupDisplayField.class);
        if (FuncUtil.isNotEmpty(portalGroupDisplayField)) {
            column.setDisplayGroupName(portalGroupDisplayField.value());
        }
    }

    private void handleConvertField(Field field, SysPortalColumn column) {
        Convert convertAnno = field.getAnnotation(Convert.class);
        if (FuncUtil.isNotEmpty(convertAnno)) {
            column.setAddShow(CommonConst.NO);
            column.setEditShow(CommonConst.NO);
            column.setFilterAble(CommonConst.NO);
            column.setSortAble(CommonConst.NO);
        }
    }

    private void handleBindField(Field field, SysPortalColumn column) {
        BindRepo bindRepoAnno = field.getAnnotation(BindRepo.class);
        if (FuncUtil.isNotEmpty(bindRepoAnno)) {
            column.setAddShow(CommonConst.NO);
            column.setEditShow(CommonConst.NO);
            column.setFilterAble(CommonConst.NO);
            column.setSortAble(CommonConst.NO);
        }
        // 集合绑定字段（原 @BindFieldList/@BindEntityList 标记）不作为门户列展示
        if (Collection.class.isAssignableFrom(field.getType())) {
            column.setAddShow(CommonConst.NO);
            column.setEditShow(CommonConst.NO);
            column.setFilterAble(CommonConst.NO);
            column.setSortAble(CommonConst.NO);
        }
    }

    private void handlePortalDictField(Field field, SysPortalColumn column) {
        PortalDictField portalDictField = PortalAnnotationUtil.fetch(field,
                com.bidr.admin.config.PortalDictField.class);
        if (FuncUtil.isNotEmpty(portalDictField)) {
            MetaDict metaDict = portalDictField.value().getAnnotation(MetaDict.class);
            if (FuncUtil.isNotEmpty(metaDict)) {
                column.setFieldType(PortalFieldDict.ENUM.getValue());
                column.setReference(metaDict.value());
            }
            MetaTreeDict metaTreeDict = portalDictField.value().getAnnotation(MetaTreeDict.class);
            if (FuncUtil.isNotEmpty(metaTreeDict)) {
                column.setFieldType(PortalFieldDict.TREE.getValue());
                column.setReference(metaTreeDict.value());
            }
        }
    }

    private void handlePortalMoneyField(Field field, SysPortalColumn column) {
        PortalMoneyField portalMoneyField = PortalAnnotationUtil.fetch(field,
                com.bidr.admin.config.PortalMoneyField.class);
        if (FuncUtil.isNotEmpty(portalMoneyField)) {
            column.setFieldType(PortalFieldDict.MONEY.getValue());
            column.setReference(StringUtil.joinWith(",", Integer.valueOf(portalMoneyField.fix()).toString(),
                    Integer.valueOf(portalMoneyField.unit()).toString()));
            column.setSortAble(CommonConst.YES);
            column.setSummaryAble(CommonConst.YES);
        }
    }

    private void handlePortalPercentField(Field field, SysPortalColumn column) {
        PortalPercentField portalPercentField = PortalAnnotationUtil.fetch(field,
                com.bidr.admin.config.PortalPercentField.class);
        if (FuncUtil.isNotEmpty(portalPercentField)) {
            column.setFieldType(PortalFieldDict.PERCENT.getValue());
            column.setReference(StringUtil.joinWith(",", Integer.valueOf(portalPercentField.fix()).toString(),
                    Integer.valueOf(portalPercentField.unit()).toString()));
            column.setSortAble(CommonConst.YES);
        }
    }

    private void handlePortalImageField(Field field, SysPortalColumn column) {
        PortalImageField portalImageField = PortalAnnotationUtil.fetch(field,
                com.bidr.admin.config.PortalImageField.class);
        if (FuncUtil.isNotEmpty(portalImageField)) {
            column.setFieldType(PortalFieldDict.IMAGE.getValue());
            column.setFilterAble(CommonConst.NO);
        }
    }

    private void handlePortalAudioField(Field field, SysPortalColumn column) {
        PortalAudioField portalAudioField = PortalAnnotationUtil.fetch(field,
                com.bidr.admin.config.PortalAudioField.class);
        if (FuncUtil.isNotEmpty(portalAudioField)) {
            column.setFieldType(PortalFieldDict.AUDIO.getValue());
            column.setFilterAble(CommonConst.NO);
        }
    }

    /**
     * 长文本列只声明字段类型；可筛选性由 {@link PortalNoFilterField} 一处管辖（本 handler 不写 filter，
     * 避免叠在 Convert/Bind/集合列上时把它们的 filter=NO 翻回 YES；备注类长文本按种子口径可筛）。
     */
    private void handlePortalTextAreaField(Field field, SysPortalColumn column) {
        if (PortalAnnotationUtil.has(field, com.bidr.admin.config.PortalTextAreaField.class)) {
            column.setFieldType(PortalFieldDict.TEXT.getValue());
        }
    }

    private void handlePortalDisableField(Field field, SysPortalColumn column) {
        if (PortalAnnotationUtil.has(field, com.bidr.admin.config.PortalDisableField.class)) {
            column.setEnable(CommonConst.NO);
        }
    }

    private void handlePortalEditAbleField(Field field, SysPortalColumn column) {
        if (PortalAnnotationUtil.has(field, com.bidr.admin.config.PortalEditAbleField.class)) {
            column.setEditAble(CommonConst.YES);
        }
    }

    private void handlePortalLargeField(Field field, SysPortalColumn column) {
        PortalLargeField portalLargeField = PortalAnnotationUtil.fetch(field,
                com.bidr.admin.config.PortalLargeField.class);
        if (FuncUtil.isNotEmpty(portalLargeField)) {
            column.setDetailSize(portalLargeField.size());
            column.setAddSize(portalLargeField.size());
            column.setEditSize(portalLargeField.size());
        }
    }

    @Override
    public void fillToken(LoginRes token) {
        Map<String, Object> map = tokenService.getTokenValue();
        Map<Long, RoleInfo> roleInfoMap = JsonUtil.readJson(map.get(TokenItem.ROLE_MAP.name()), Map.class, Long.class,
                RoleInfo.class);
        if (roleInfoMap != null) {
            for (Long roleId : roleInfoMap.keySet()) {
                if (ROLE_BIND_PORTAL_MAP.containsKey(roleId)) {
                    tokenService.putItem(PortalTokenItem.PORTAL_ROLE, roleId);
                    log.info("实体显示配置使用[{}]方案", roleInfoMap.get(roleId).getRoleName());
                    return;
                }
            }
        }
        tokenService.putItem(PortalTokenItem.PORTAL_ROLE, DEFAULT_CONFIG_ROLE_ID);
    }

    public List<KeyValueResVO> getBindRoleDict() {
        List<KeyValueResVO> resList = new ArrayList<>();
        for (Map.Entry<Long, String> entry : ROLE_BIND_PORTAL_MAP.entrySet()) {
            if (FuncUtil.isNotEmpty(entry.getValue())) {
                resList.add(new KeyValueResVO(entry.getKey().toString(), entry.getValue()));
            }
        }
        return resList;
    }

    public Collection<Long> getBindRoleIdList() {
        return ROLE_BIND_PORTAL_MAP.keySet();
    }


    @Transactional(rollbackFor = Exception.class)
    public void bindRole(Long roleId, Long templateRoleId, List<String> portalNames) {
        if (FuncUtil.isEmpty(templateRoleId)) {
            templateRoleId = DEFAULT_CONFIG_ROLE_ID;
        }
        AcRole role = acRoleService.selectById(roleId);
        Validator.assertNotNull(role, ErrCodeSys.PA_DATA_NOT_EXIST, "角色");
        if (FuncUtil.isEmpty(portalNames)) {
            // 全量绑定：清空该角色全部副本后复制模版全套
            List<PortalWithColumnsRes> templatePortalList = sysPortalService.getPortalWithColumnsByRoleId(templateRoleId);
            Validator.assertNotEmpty(templatePortalList, ErrCodeSys.PA_DATA_NOT_EXIST, "模版配置");
            unBindRole(roleId);
            for (PortalWithColumnsRes portal : templatePortalList) {
                copyPortalToRole(portal.getName(), templateRoleId, roleId);
            }
        } else {
            // 指定 portal：同步语义 —— 勾选集合作为角色副本的目标集合
            // 新增：勾选了但角色没有 → 复制；删除：角色有但未勾选 → 删副本；
            // 已有且勾选 → 保留现状（不覆盖已调整的配置）
            Set<String> targetSet = new HashSet<>(portalNames);
            for (SysPortal existing : sysPortalService.getByRoleId(roleId)) {
                if (targetSet.remove(existing.getName())) {
                    continue;
                }
                removePortalCopy(existing.getName(), roleId);
            }
            for (String portalName : targetSet) {
                copyPortalToRole(portalName, templateRoleId, roleId);
            }
        }
        ROLE_BIND_PORTAL_MAP.put(roleId, role.getRoleName());
    }

    /**
     * 复制单个 portal 配置（含列与关联表格）到目标角色。
     */
    private void copyPortalToRole(String portalName, Long templateRoleId, Long roleId) {
        SysPortal templatePortal = sysPortalService.getByName(portalName, templateRoleId);
        Validator.assertNotNull(templatePortal, ErrCodeSys.PA_DATA_NOT_EXIST, portalName + " 模版配置");
        SysPortal portal = ReflectionUtil.copy(templatePortal, SysPortal.class);
        portal.setId(null);
        portal.setRoleId(roleId);
        sysPortalService.insert(portal);
        List<SysPortalColumn> columns =
                sysPortalColumnService.getPropertyListByPortalId(templatePortal.getId(), templateRoleId);
        if (FuncUtil.isNotEmpty(columns)) {
            for (SysPortalColumn column : columns) {
                column.setId(null);
                column.setPortalId(portal.getId());
                column.setRoleId(roleId);
            }
            sysPortalColumnService.insert(columns);
        }
        List<SysPortalAssociate> associates =
                sysPortalAssociateService.getPropertyListByPortalId(templatePortal.getId(), templateRoleId);
        if (FuncUtil.isNotEmpty(associates)) {
            for (SysPortalAssociate associate : associates) {
                associate.setId(null);
                associate.setPortalId(portal.getId());
                associate.setRoleId(roleId);
            }
            sysPortalAssociateService.insert(associates);
        }
    }

    /**
     * 删除该角色下指定 portal 的副本（含列与关联表格）。
     */
    private void removePortalCopy(String portalName, Long roleId) {
        SysPortal copy = sysPortalService.getByName(portalName, roleId);
        if (FuncUtil.isNotEmpty(copy)) {
            sysPortalService.deleteById(copy.getId());
            sysPortalColumnService.deleteByPortalId(copy.getId());
            sysPortalAssociateService.deleteByPortalId(copy.getId());
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void unBindRole(Long roleId) {
        sysPortalService.deleteByRoleId(roleId);
        sysPortalColumnService.deleteByRoleId(roleId);
        sysPortalAssociateService.deleteByRoleId(roleId);
        ROLE_BIND_PORTAL_MAP.remove(roleId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void importConfig(InputStream inputStream, PortalReq req) {
        PortalWithColumnsRes portalWithColumns = JsonUtil.readStreamJson(inputStream, PortalWithColumnsRes.class);
        Validator.assertNotNull(portalWithColumns, ErrCodeSys.SYS_ERR_MSG, "配置解析失败");
        Validator.assertNotEmpty(portalWithColumns.getColumns(), ErrCodeSys.PA_DATA_NOT_EXIST, "字段配置信息");
        SysPortal portal;
        if (FuncUtil.isEmpty(req.getName())) {
            portal = sysPortalService.getByName(portalWithColumns.getName(), portalWithColumns.getRoleId());
        } else {
            portal = sysPortalService.getByName(req.getName(), req.getRoleId());
        }
        if (FuncUtil.isNotEmpty(portal)) {
            updatePortal(portalWithColumns, portal);
            updateColumnConfig(portalWithColumns, portal);
            updateAssociateConfig(portalWithColumns, portal);
        }
    }

    private void updatePortal(PortalWithColumnsRes portalWithColumns, SysPortal portal) {
        portalWithColumns.setId(portal.getId());
        portalWithColumns.setRoleId(portal.getRoleId());
        if (!FuncUtil.equals(portal.getName(), portalWithColumns.getName())) {
            portalWithColumns.setName(portal.getName());
            portalWithColumns.setDisplayName(portal.getDisplayName());
        }
        portalWithColumns.setReferenceId(portal.getReferenceId());
        portalWithColumns.setUrl(portal.getUrl());
        portalWithColumns.setBean(portal.getBean());
        sysPortalService.updateById(portalWithColumns);
    }

    private void updateColumnConfig(PortalWithColumnsRes portalWithColumns, SysPortal portal) {
        List<SysPortalColumn> columns = sysPortalColumnService.getPropertyListByPortalId(portal.getId(),
                portal.getRoleId());
        Map<String, SysPortalColumn> map = ReflectionUtil.reflectToMap(columns, "portalId", "roleId", "property");
        List<SysPortalColumn> newColumns = new ArrayList<>();
        if (FuncUtil.isNotEmpty(portalWithColumns.getColumns())) {
            for (SysPortalColumn column : portalWithColumns.getColumns()) {
                SysPortalColumn sysPortalColumn = map.get(
                        StringUtil.join(portal.getId().toString(), column.getRoleId().toString(),
                                column.getProperty()));
                if (FuncUtil.isNotEmpty(sysPortalColumn)) {
                    column.setRoleId(portal.getRoleId());
                    column.setPortalId(portal.getId());
                    column.setId(sysPortalColumn.getId());
                    newColumns.add(column);
                }
            }
            if (FuncUtil.isNotEmpty(newColumns)) {
                sysPortalColumnService.updateById(newColumns);
            }
        }
    }

    private void updateAssociateConfig(PortalWithColumnsRes portalWithColumns, SysPortal portal) {
        List<SysPortalAssociate> associates = sysPortalAssociateService.getPropertyListByPortalId(portal.getId(),
                portal.getRoleId());
        Map<String, SysPortalAssociate> map = ReflectionUtil.reflectToMap(associates, "portalId", "roleId", "title");
        List<SysPortalAssociate> resList = ReflectionUtil.copyList(portalWithColumns.getAssociates(),
                SysPortalAssociate.class);
        List<SysPortalAssociate> newAssociate = new ArrayList<>();
        if (FuncUtil.isNotEmpty(portalWithColumns.getColumns())) {
            for (SysPortalAssociate associate : resList) {
                SysPortalAssociate sysPortalAssociate = map.get(
                        StringUtil.join(portal.getId().toString(), associate.getRoleId().toString(),
                                associate.getTitle()));
                if (FuncUtil.isNotEmpty(sysPortalAssociate)) {
                    sysPortalAssociate.setRoleId(portal.getRoleId());
                    sysPortalAssociate.setPortalId(portal.getId());
                    sysPortalAssociate.setId(sysPortalAssociate.getId());
                    newAssociate.add(sysPortalAssociate);
                }
            }
            if (FuncUtil.isNotEmpty(newAssociate)) {
                sysPortalAssociateService.updateById(newAssociate);
            }
        }
    }

    public String getPortalSql(String name) {
        Object bean = resolvePortalBean(name);
        // 动态Portal（Matrix/Dataset）多个配置共享同一个Bean，无法从Bean本身区分，
        // 需要按Portal名称反查对应驱动生成SQL；传统Portal每个配置对应独立Bean，走原有逻辑
        if (bean instanceof PortalSqlInf) {
            return ((PortalSqlInf) bean).getPortalSql(name);
        }
        return ((AdminControllerInf<?, ?>) bean).getPortalSql();
    }

    /**
     * 按 Portal 配置名解析其控制器 Bean；sys_portal.bean 可能存类名首字母大写（如 OmClueController），
     * Spring 默认 Bean 名为首字母小写，故未命中原始名时回落 decapitalize 后再查
     */
    private Object resolvePortalBean(String name) {
        SysPortal sysPortal = sysPortalService.getByNameOrDefault(name, PortalConfigContext.getPortalConfigRoleId());
        Validator.assertNotNull(sysPortal, ErrCodeSys.PA_DATA_NOT_EXIST, name);
        String beanName = sysPortal.getBean();
        Object bean = FuncUtil.isNotEmpty(beanName) ? BeanUtil.getBean(beanName) : null;
        if (bean == null && FuncUtil.isNotEmpty(beanName)) {
            bean = BeanUtil.getBean(java.beans.Introspector.decapitalize(beanName));
        }
        Validator.assertNotNull(bean, ErrCodeSys.PA_DATA_NOT_EXIST, name);
        return bean;
    }

    public PortalQuerySqlRes getEntityGeneralSql(String name, QueryConditionReq req) {
        Object bean = resolvePortalBean(name);
        Validator.assertTrue(bean instanceof AdminBaseQueryControllerInf, ErrCodeSys.PA_DATA_NOT_SUPPORT, "实体Portal查询SQL回显");
        return ((AdminBaseQueryControllerInf<?, ?>) bean).buildGeneralQuerySql(req);
    }

    public PortalQuerySqlRes getEntityAdvancedSql(String name, AdvancedQueryReq req) {
        Object bean = resolvePortalBean(name);
        Validator.assertTrue(bean instanceof AdminBaseQueryControllerInf, ErrCodeSys.PA_DATA_NOT_SUPPORT, "实体Portal查询SQL回显");
        return ((AdminBaseQueryControllerInf<?, ?>) bean).buildAdvancedQuerySql(req);
    }

    public PortalQuerySqlRes getEntityPivotSql(String name, AdvancedPivotReq req) {
        Object bean = resolvePortalBean(name);
        Validator.assertTrue(bean instanceof AdminStatisticPivotInf, ErrCodeSys.PA_DATA_NOT_SUPPORT, "实体Portal透视SQL回显");
        return ((AdminStatisticPivotInf<?, ?>) bean).buildPivotSql(req);
    }

    public PortalQuerySqlRes getEntityGeneralSummarySql(String name, GeneralSummaryReq req) {
        Object bean = resolvePortalBean(name);
        Validator.assertTrue(bean instanceof AdminStatisticSummaryInf, ErrCodeSys.PA_DATA_NOT_SUPPORT, "实体Portal汇总SQL回显");
        return ((AdminStatisticSummaryInf<?, ?>) bean).buildGeneralSummarySql(req);
    }

    public PortalQuerySqlRes getEntityAdvancedSummarySql(String name, AdvancedSummaryReq req) {
        Object bean = resolvePortalBean(name);
        Validator.assertTrue(bean instanceof AdminStatisticSummaryInf, ErrCodeSys.PA_DATA_NOT_SUPPORT, "实体Portal汇总SQL回显");
        return ((AdminStatisticSummaryInf<?, ?>) bean).buildAdvancedSummarySql(req);
    }
}
