import java.util.concurrent.atomic.AtomicLong;

/**
 * big() and small() on two threads, each looping for a fixed time; prints the bytes each allocated.
 */
public class AllocThreads {
  static volatile Object sinkA, sinkB;
  static final AtomicLong BIG = new AtomicLong();
  static final AtomicLong SMALL = new AtomicLong();

  static void big() {
    for (int i = 0; i < 48; i++) sinkA = new byte[64 * 1024];
    BIG.addAndGet(48L * (64 * 1024 + 16));
  }

  static void small() {
    for (int i = 0; i < 16384; i++) sinkB = new byte[64];
    SMALL.addAndGet(16384L * (64 + 16));
  }

  public static void main(String[] args) throws Exception {
    long end = System.nanoTime() + Long.parseLong(args[0]) * 1_000_000_000L;
    Thread a =
        new Thread(
            () -> {
              while (System.nanoTime() < end) big();
            },
            "big");
    Thread b =
        new Thread(
            () -> {
              while (System.nanoTime() < end) small();
            },
            "small");
    a.start();
    b.start();
    a.join();
    b.join();
    System.out.println("big bytes   " + BIG.get());
    System.out.println("small bytes " + SMALL.get());
  }
}
