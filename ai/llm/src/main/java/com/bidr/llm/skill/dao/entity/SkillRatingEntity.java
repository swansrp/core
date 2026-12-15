package com.bidr.llm.skill.dao.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 回答评价快照表实体（sys_skill_rating）——MySQL 持久化正源。
 *
 * <p>取消评价走软删 status=deleted，过期由 expire_time 时间筛选，行本身保留供运营/回归分析。</p>
 */
@Data
@TableName("sys_skill_rating")
public class SkillRatingEntity {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("rating_id")
    private String ratingId;

    @TableField("skill_code")
    private String skillCode;

    @TableField("conversation_id")
    private String conversationId;

    @TableField("message_id")
    private String messageId;

    @TableField("operator")
    private String operator;

    @TableField("question")
    private String question;

    @TableField("answer")
    private String answer;

    @TableField("rating")
    private String rating;

    @TableField("status")
    private String status;

    @TableField("message_time")
    private Long messageTime;

    @TableField("rating_time")
    private Long ratingTime;

    @TableField("expire_time")
    private Long expireTime;

    @TableField("ext")
    private String ext;

    @TableField(value = "create_by", fill = FieldFill.INSERT)
    private String createBy;

    @TableField(value = "create_at", fill = FieldFill.INSERT)
    private Date createAt;

    @TableField(value = "update_by", fill = FieldFill.INSERT_UPDATE)
    private String updateBy;

    @TableField(value = "update_at", fill = FieldFill.INSERT_UPDATE)
    private Date updateAt;

    @TableField("`valid`")
    private String valid;
}
