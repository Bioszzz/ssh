package javax.management;

/** Android 没有 javax.management；Apache MINA SSHD ExceptionUtils 异常解包会用到，最小兼容桩。 */
public class MBeanException extends Exception {
    private final Exception target;

    public MBeanException(Exception e) {
        super(e == null ? null : e.toString());
        this.target = e;
    }

    public Exception getTargetException() {
        return target;
    }
}
