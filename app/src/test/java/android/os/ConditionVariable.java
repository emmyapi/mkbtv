package android.os;

/** JVM stand-in for the Android class, so unit tests can run Media3's real SimpleCache. */
public class ConditionVariable {
    private boolean opened;

    public ConditionVariable() {}

    public ConditionVariable(boolean state) { opened = state; }

    public synchronized void open() {
        opened = true;
        notifyAll();
    }

    public synchronized void close() { opened = false; }

    public synchronized void block() {
        while (!opened) {
            try {
                wait();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
