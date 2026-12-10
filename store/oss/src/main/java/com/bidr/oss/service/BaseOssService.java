package com.bidr.oss.service;

import com.bidr.kernel.constant.db.SqlConstant;
import com.bidr.kernel.utils.*;
import com.bidr.oss.constant.OssConst;
import com.bidr.oss.constant.dict.OssTypeDict;
import com.bidr.oss.dao.entity.SaObjectStorage;
import com.bidr.oss.dao.repository.SaObjectStorageService;
import com.bidr.oss.vo.UploadRes;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Date;

/**
 * Title: BaseOssService
 * Description: Copyright: Copyright (c) 2023
 *
 * @author Sharp
 * @since 2024/02/25 23:23
 */
@Service
public abstract class BaseOssService implements ObjectStorageService {

    @Value("${oss.appKey}")
    protected String appKey;
    @Value("${oss.appSecret}")
    protected String appSecret;
    @Value("${oss.endpoint}")
    protected String endpoint;
    @Value("${oss.bucket}")
    protected String bucketName;
    /**
     * 公网出口链接前缀（形如 https://www.bidr.com.cn/oss）：配置后出口链接统一改写为公网形态，
     * 网关侧剥 /oss 前缀并还原 Host=endpoint（SigV4 签名校验的是还原后的 endpoint 视角，不受改写影响）。
     * 空=不改写（纯内网现场默认态）
     */
    @Value("${oss.public-url:}")
    protected String publicUrl;
    @Resource
    private SaObjectStorageService saObjectStorageService;

    @Override
    public String buildObjectName(HttpServletRequest request, MultipartFile file, String folder, String type,
                                  String fileName) {
        if (FuncUtil.isEmpty(fileName)) {
            fileName = buildFileName(file.getOriginalFilename(), HttpUtil.getRemoteIp(request));
        } else {
            fileName = formatFileName(fileName);
        }
        return concatObjectName(folder, type, fileName);
    }

    /**
     * 生成对象名（分片上传初始化时无完整文件体，按原始文件名生成随机对象名）
     *
     * @param request      请求
     * @param originalName 原始文件名（含后缀）
     * @param folder       文件夹
     * @param type         文件类型
     * @return 对象名
     */
    public String buildObjectName(HttpServletRequest request, String originalName, String folder, String type) {
        String fileName = buildFileName(originalName, HttpUtil.getRemoteIp(request));
        return concatObjectName(folder, type, fileName);
    }

    /**
     * 按项目名/文件夹/类型/日期拼接对象名
     */
    private String concatObjectName(String folder, String type, String fileName) {
        OssTypeDict ossType = getFileType(fileName, type);
        String fileType = ossType.name().toLowerCase();
        String folderName = BeanUtil.getProperty("my.project.name");
        if (FuncUtil.isNotEmpty(folder)) {
            folderName = folderName + OssConst.SEP + folder;
        }
        folderName =
                folderName + OssConst.SEP + fileType + OssConst.SEP + DateUtil.formatDate(new Date(), DateUtil.DATE);
        return folderName + OssConst.SEP + fileName;
    }

    @Override
    public OssTypeDict getFileType(String fileName, String type) {
        OssTypeDict ossType = OssTypeDict.getByFileName(fileName);
        if (ossType.equals(OssTypeDict.OTHER)) {
            ossType = DictEnumUtil.getEnumByValue(type, OssTypeDict.class, OssTypeDict.OTHER);
        }
        return ossType;
    }

    @Override
    public String buildFileName(String originalName, String ip) {
        String suffix = "";
        if (StringUtils.isNotBlank(originalName)) {
            suffix = originalName.substring(originalName.lastIndexOf("."));
        }
        return Md5Util.MD5(originalName + ip + (new Date())) + suffix;
    }

    @Override
    public String formatFileName(String fileName) {
        if (StringUtils.isNotBlank(fileName)) {
            if (StringUtils.startsWith(fileName, OssConst.SEP)) {
                fileName = fileName.substring(1);
            }
            if (StringUtils.endsWith(fileName, OssConst.SEP)) {
                fileName = fileName.substring(0, fileName.length() - 2);
            }
        }
        return fileName;
    }

    @Override
    public UploadRes buildUploadVO(SaObjectStorage oss) {
        UploadRes res = new UploadRes();
        res.setFileName(oss.getName());
        res.setFileSize(oss.getSize());
        res.setUrl(oss.getUri());
        return res;
    }

    @Override
    public SaObjectStorage record(String name, String type, String uri, Long fileSize) {
        SaObjectStorage os = new SaObjectStorage();
        String[] split = name.split("/");
        os.setName(split[split.length - 1]);
        String fileType = getFileType(os.getName(), type).getValue();
        os.setKey(name);
        os.setUri(uri + "?t=" + System.currentTimeMillis());
        os.setType(fileType);
        os.setSize(fileSize);
        os.setValid(SqlConstant.VALID);
        saObjectStorageService.insertOrUpdate(os, SaObjectStorage::getUri);
        return os;
    }

    public String getKey(String url) {
        String path = url.split("\\?")[0];
        // path-style（endpoint/bucket/key）：bucket 为路径段
        int idx = path.indexOf(bucketName + OssConst.SEP);
        if (idx >= 0) {
            return path.substring(idx + bucketName.length() + 1);
        }
        // 虚拟主机式（bucket.endpoint/key，如 TOS/ALI 签名地址）：bucket 在子域名，取 host 后路径
        int schemeEnd = path.indexOf("//");
        int pathStart = path.indexOf('/', schemeEnd + 2);
        return pathStart >= 0 ? path.substring(pathStart + 1) : path;
    }

    // ===================== 各实现共享的工具方法（预签名下载/内联预览、Content-Type 推断） =====================

    /** 构造 RFC 5987 编码的下载头（支持中文文件名） */
    protected static String contentDisposition(String fileName) {
        return "attachment; filename*=UTF-8''" + urlEncode(fileName);
    }

    /** 构造内联展示头（支持中文文件名；无文件名时仅声明 inline） */
    protected static String inlineDisposition(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return "inline";
        }
        return "inline; filename*=UTF-8''" + urlEncode(fileName);
    }

    private static String urlEncode(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 按扩展名推断浏览器内联展示用 MIME（仅覆盖可直接预览的类别，推断不到返回 null 不覆盖） */
    protected static String contentTypeOf(String name) {
        int dot = name == null ? -1 : name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return null;
        }
        switch (name.substring(dot + 1).toLowerCase()) {
            case "jpg": case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "bmp": return "image/bmp";
            case "mp4": case "m4v": return "video/mp4";
            case "webm": return "video/webm";
            case "mov": return "video/quicktime";
            case "mp3": return "audio/mpeg";
            case "wav": return "audio/wav";
            case "flac": return "audio/flac";
            case "aac": return "audio/aac";
            case "ogg": return "audio/ogg";
            case "m4a": return "audio/mp4";
            case "pdf": return "application/pdf";
            case "zip": return "application/zip";
            case "json": return "application/json";
            case "xml": return "application/xml";
            case "html": return "text/html";
            case "css": return "text/css";
            case "js": return "application/javascript";
            case "txt": case "md": case "log": case "csv": case "ini": case "conf":
            case "yml": case "yaml": case "java": case "py": case "sh": case "ts":
                return "text/plain";
            default: return null;
        }
    }

    /** 对象存储 Content-Type：优先客户端上传类型，octet-stream/缺失时按扩展名推断 */
    protected static String resolveContentType(String clientType, String objectName) {
        if (clientType != null && !clientType.isEmpty() && !"application/octet-stream".equals(clientType)) {
            return clientType;
        }
        String mime = contentTypeOf(objectName);
        return mime != null ? mime : "application/octet-stream";
    }

    /** 读尽输入流为字节（各家 SDK 的对象体流语义不同：只负责读，不负责关流） */
    protected static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) != -1) {
            out.write(chunk, 0, n);
        }
        return out.toByteArray();
    }

}
