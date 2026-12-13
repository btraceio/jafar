import java.util.concurrent.atomic.AtomicLong;

/**
 * One thread alternating big() (one 64 KiB array) and small() (344 64-byte arrays) for a fixed
 * time; prints the bytes each method allocated.
 */
public class AllocInterleaved {
  static volatile Object sinkA, sinkB;
  static final AtomicLong BIG = new AtomicLong();
  static final AtomicLong SMALL = new AtomicLong();

  static void big() {
    sinkA = new byte[64 * 1024];
    BIG.addAndGet(64 * 1024 + 16);
  }

  static void small() {
    for (int i = 0; i < 344; i++) sinkB = new byte[64];
    SMALL.addAndGet(344L * (64 + 16));
  }

  public static void main(String[] args) throws Exception {
    long end = System.nanoTime() + Long.parseLong(args[0]) * 1_000_000_000L;
    Thread t =
        new Thread(
            () -> {
              while (System.nanoTime() < end) {
                big();
                small();
              }
            },
            "mixed");
    t.start();
    t.join();
    System.out.println("big bytes   " + BIG.get());
    System.out.println("small bytes " + SMALL.get());
  }
}
