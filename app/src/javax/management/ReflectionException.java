package javax.management;

/**
 * Android 没有 javax.management。Apache MINA SSHD 的 ExceptionUtils.peelException()
 * 会 instanceof / 强转这个类，缺类时一旦走到异常处理分支就会抛
 * NoClassDefFoundError: Failed resolution of: Ljavax/management/ReflectionException，
 * 把真正的启动异常盖掉。这里放一个最小兼容桩，只保留 MINA 用到的方法。
 */
public class ReflectionException extends Exception {
    private final Exception target;

    public ReflectionException(Exception e) {
        super(e == null ? null : e.toString());
        this.target = e;
    }

    public Exception getTargetException() {
        return target;
    }
}
