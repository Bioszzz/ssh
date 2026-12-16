package com.biozzz.sshserver;

import org.apache.sshd.common.config.keys.AuthorizedKeyEntry;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.List;

/**
 * 授权公钥：就是 filesDir/authorized_keys，一行一把（OpenSSH 格式）。
 * 不依赖 android.*，JVM 自测可直接用。
 */
public final class AuthStore {

    public static final class Entry {
        public String line;
        public PublicKey key;
        public String type = "?";
        public String comment = "";
        public String fp = "";
        public String error;
        public boolean ok() { return key != null; }
    }

    private final File file;
    private final List<Entry> entries = new ArrayList<Entry>();
    private long mtime = -1;

    public AuthStore(File f) {
        file = f;
        load();
    }

    private void reloadIfChanged() {
        long m = file.isFile() ? file.lastModified() : 0;
        if (m != mtime) load();
    }

    public synchronized void load() {
        entries.clear();
        mtime = file.isFile() ? file.lastModified() : 0;
        if (!file.isFile()) return;
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                entries.add(parse(line));
            }
        } catch (Throwable t) {
            AppLog.e("auth", "读 authorized_keys 失败", t);
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignore) { }
        }
    }

    public static Entry parse(String line) {
        Entry en = new Entry();
        en.line = line.trim();
        try {
            AuthorizedKeyEntry e = AuthorizedKeyEntry.parseAuthorizedKeyEntry(en.line);
            if (e == null) throw new IllegalArgumentException("不是合法的公钥行");
            PublicKey pk = e.resolvePublicKey(null, PublicKeyEntryResolver.IGNORING);
            if (pk == null) throw new IllegalArgumentException("解析不出公钥");
            en.key = pk;
            en.type = String.valueOf(KeyUtils.getKeyType(pk));
            en.comment = e.getComment() == null ? "" : e.getComment();
            en.fp = KeyUtils.getFingerPrint(pk);
        } catch (Throwable t) {
            en.error = String.valueOf(t.getMessage() == null ? t.toString() : t.getMessage());
            en.fp = "无法解析";
        }
        return en;
    }

    public synchronized List<Entry> list() {
        reloadIfChanged();
        return new ArrayList<Entry>(entries);
    }

    /**
     * 支持一次贴多行；返回 null 表示全部成功，否则返回错误说明。
     */
    public synchronized String add(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "内容是空的";
        String[] lines = raw.split("\\r?\\n");
        StringBuilder err = new StringBuilder();
        List<Entry> added = new ArrayList<Entry>();
        for (String s : lines) {
            s = s.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            Entry en = parse(s);
            if (!en.ok()) {
                if (err.length() > 0) err.append("；");
                err.append("无法解析（").append(en.error).append("）");
                continue;
            }
            boolean dup = false;
            for (Entry old : entries) {
                if (old.ok() && KeyUtils.compareKeys(old.key, en.key)) { dup = true; break; }
            }
            if (!dup) {
                entries.add(en);
                added.add(en);
            }
        }
        if (!added.isEmpty()) save();
        if (err.length() > 0) return err.toString();
        if (added.isEmpty()) return "这把公钥已经在列表里了";
        return null;
    }

    public synchronized void remove(Entry en) {
        entries.remove(en);
        save();
    }

    public synchronized boolean isAuthorized(PublicKey key) {
        if (key == null) return false;
        reloadIfChanged();
        for (Entry e : entries) {
            if (!e.ok()) continue;
            try {
                if (KeyUtils.compareKeys(e.key, key)) return true;
            } catch (Throwable ignore) { }
        }
        return false;
    }

    private void save() {
        OutputStreamWriter w = null;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            File tmp = new File(file.getAbsolutePath() + ".tmp");
            w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8);
            for (Entry e : entries) {
                if (e.ok()) w.write(e.line + "\n");
            }
            w.close();
            w = null;
            if (file.exists()) file.delete();
            if (!tmp.renameTo(file)) {
                // 个别文件系统 rename 覆盖不生效，退回复制
                FileOutputStream fo = new FileOutputStream(file);
                FileInputStream fi = new FileInputStream(tmp);
                try {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = fi.read(buf)) > 0) fo.write(buf, 0, n);
                } finally {
                    fi.close();
                    fo.close();
                }
                tmp.delete();
            }
            mtime = file.lastModified();
        } catch (Throwable t) {
            AppLog.e("auth", "写 authorized_keys 失败", t);
        } finally {
            if (w != null) try { w.close(); } catch (Throwable ignore) { }
        }
    }
}