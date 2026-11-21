package com.fongmi.android.tv.dialog;
import org.junit.Test;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.Assert.assertTrue;

/** 管理页文件管理：手动解压 + 纯文本编辑的路由与前端入口契约。 */
public class ManageFileToolsContractTest {

    private static String read(String path) throws Exception {
        return new String(Files.readAllBytes(Path.of(path)), StandardCharsets.UTF_8);
    }

    @Test
    public void backendRegistersRoutes() throws Exception {
        String manage = read("src/main/java/com/fongmi/android/tv/server/process/Manage.java");
        assertTrue(manage.contains("case \"/manage/file/extract\" -> fileExtract"));
        assertTrue(manage.contains("case \"/manage/file/read\" -> fileRead"));
        assertTrue(manage.contains("case \"/manage/file/save\" -> fileSave"));
        assertTrue("文本编辑必须限制扩展名", manage.contains("EDITABLE_EXT"));
        assertTrue("文本编辑必须限制大小", manage.contains("TEXT_MAX_BYTES"));
        assertTrue("路径必须在根目录内", manage.contains("inside(root, file)"));
    }

    @Test
    public void extractRejectsZipSlip() throws Exception {
        String sync = read("src/main/java/com/fongmi/android/tv/utils/SyncFiles.java");
        assertTrue("解压入口必须存在", sync.contains("extractArchiveTo"));
        assertTrue("解压必须复用 normalize 防 Zip Slip", sync.contains("String path = normalize(entry.getName());"));
        assertTrue("解压必须校验目标在目录内", sync.contains("if (!inside(base, out)) continue;"));
    }

    @Test
    public void frontendHasButtonsAndDialogs() throws Exception {
        String js = read("src/main/assets/js/manage.js");
        String html = read("src/main/assets/manage.html");
        assertTrue(js.contains("showExtractDialog"));
        assertTrue(js.contains("openTextEditor"));
        assertTrue(js.contains("/manage/file/extract"));
        assertTrue(js.contains("/manage/file/read"));
        assertTrue(js.contains("/manage/file/save"));
        assertTrue("解压仅在本地模式显示", js.contains("localOnly && isZipPath(path)"));
        assertTrue(html.contains("id=\"extractDialog\""));
        assertTrue(html.contains("id=\"textEditorDialog\""));
        assertTrue(html.contains("id=\"extractOverwrite\""));
    }
}