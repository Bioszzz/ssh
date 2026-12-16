package org.slf4j.impl;

import com.biozzz.sshserver.AppLog;

import org.slf4j.ILoggerFactory;
import org.slf4j.Logger;
import org.slf4j.helpers.FormattingTuple;
import org.slf4j.helpers.MarkerIgnoringBase;
import org.slf4j.helpers.MessageFormatter;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 极简 slf4j 1.7 绑定：把 MINA SSHD 的日志接到 AppLog 的环形缓冲里，界面能直接看到。
 * 只输出 info 及以上；debug/trace 直接丢掉（MINA 的 debug 非常吵）。
 */
public class StaticLoggerBinder {

    public static String REQUESTED_API_VERSION = "1.7.32";
    private static final StaticLoggerBinder SINGLETON = new StaticLoggerBinder();
    private static final ILoggerFactory FACTORY = new ILoggerFactory() {
        private final ConcurrentHashMap<String, Logger> map = new ConcurrentHashMap<String, Logger>();

        @Override
        public Logger getLogger(String name) {
            Logger l = map.get(name);
            if (l == null) {
                l = new SimpleLogger(name);
                map.put(name, l);
            }
            return l;
        }
    };

    public static StaticLoggerBinder getSingleton() {
        return SINGLETON;
    }

    public ILoggerFactory getLoggerFactory() {
        return FACTORY;
    }

    public String getLoggerFactoryClassStr() {
        return "com.biozzz.sshserver.Slf4jFactory";
    }

    static final class SimpleLogger extends MarkerIgnoringBase {
        SimpleLogger(String name) {
            this.name = name;
        }

        private static String tag() {
            String n = Thread.currentThread().getName();
            return n == null ? "mina" : "mina";
        }

        private void out(String level, String fmt, Object... args) {
            if (fmt == null && (args == null || args.length == 0)) {
                AppLog.write(level, "mina", "");
                return;
            }
            FormattingTuple ft = MessageFormatter.arrayFormat(fmt, args);
            String msg = ft.getMessage();
            if (ft.getThrowable() != null) msg = msg + " | " + ft.getThrowable();
            AppLog.write(level, "mina", msg);
        }

        @Override public boolean isTraceEnabled() { return false; }
        @Override public void trace(String msg) { }
        @Override public void trace(String format, Object arg) { }
        @Override public void trace(String format, Object arg1, Object arg2) { }
        @Override public void trace(String format, Object... arguments) { }
        @Override public void trace(String msg, Throwable t) { }

        @Override public boolean isDebugEnabled() { return false; }
        @Override public void debug(String msg) { }
        @Override public void debug(String format, Object arg) { }
        @Override public void debug(String format, Object arg1, Object arg2) { }
        @Override public void debug(String format, Object... arguments) { }
        @Override public void debug(String msg, Throwable t) { }

        @Override public boolean isInfoEnabled() { return true; }
        @Override public void info(String msg) { out("I", msg); }
        @Override public void info(String format, Object arg) { out("I", format, arg); }
        @Override public void info(String format, Object arg1, Object arg2) { out("I", format, arg1, arg2); }
        @Override public void info(String format, Object... arguments) { out("I", format, arguments); }
        @Override public void info(String msg, Throwable t) { out("I", msg, t); }

        @Override public boolean isWarnEnabled() { return true; }
        @Override public void warn(String msg) { out("W", msg); }
        @Override public void warn(String format, Object arg) { out("W", format, arg); }
        @Override public void warn(String format, Object arg1, Object arg2) { out("W", format, arg1, arg2); }
        @Override public void warn(String format, Object... arguments) { out("W", format, arguments); }
        @Override public void warn(String msg, Throwable t) { out("W", msg, t); }

        @Override public boolean isErrorEnabled() { return true; }
        @Override public void error(String msg) { out("E", msg); }
        @Override public void error(String format, Object arg) { out("E", format, arg); }
        @Override public void error(String format, Object arg1, Object arg2) { out("E", format, arg1, arg2); }
        @Override public void error(String format, Object... arguments) { out("E", format, arguments); }
        @Override public void error(String msg, Throwable t) { out("E", msg, t); }
    }
}