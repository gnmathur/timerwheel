# timerwheel

A small, dependency-free timer wheel library for Java 21.

It schedules and cancels timeouts in O(1), which is what you want when a program juggles a large
number of timers and cancels almost all of them before they fire: request deadlines, idle
connections, retries, session expiry, heartbeats.

The library has two layers:

- **`TickTimer`**: single-threaded engines on a counter of ticks, with no threads and no wall clock.
  There are four, from the textbook (Varghese & Lauck, 1987) to production grade:

  | Factory | Data structure | schedule | cancel | per tick | delay limit |
  |---|---|---|---|---|---|
  | `TickTimer.heap()` | binary heap, lazy cancel | O(log n) | O(1)* | O(log n) per expiry | none |
  | `TickTimer.wheel(n)` | simple timing wheel | O(1) | O(1) | O(expiring) | `n - 1` ticks |
  | `TickTimer.hashedWheel(n)` | hashed wheel with rounds (Netty style) | O(1) | O(1) | O(timers in bucket) | none |
  | `TickTimer.hierarchicalWheel(n)` | hierarchical wheels (Kafka / Linux style) | O(1) | O(1) | O(expiring), plus amortised cascades | none |

  \* the heap marks the entry and leaves it in place until its deadline.

- **`WheelTimer`**: the thread-safe timer you use in an application. It puts any engine behind a
  worker thread and a real clock. `ManualWheelTimer` is the same thing driven by a virtual clock,
  for tests.

Only the package `dev.gmathur.timerwheel` is exported from the JPMS module. All implementations
are package-private and created by static factories, so callers depend on interfaces alone.

## Requirements

- JDK 21 or newer.
- Nothing else. The Maven Wrapper (`./mvnw`) downloads Maven 3.9.11 on first use.

## Build

```sh
./mvnw verify
```

That compiles with `-Xlint:all` (there are no warnings), runs the tests, and
builds three jars in `timerwheel/target/`: the library, its sources and its Javadoc.
It also builds the benchmark jar, `benchmarks/target/benchmarks.jar`.

Other useful commands:

```sh
./mvnw test                                      # just the tests
./mvnw -pl timerwheel test -Dtest=DifferentialTest  # one test class
./mvnw -pl timerwheel test -Dtest='*Example'     # just the use-case examples
./mvnw install -DskipTests                       # put the library in ~/.m2 for other projects
```

## Use

Add the dependency (after `./mvnw install`):

```xml
<dependency>
  <groupId>dev.gmathur</groupId>
  <artifactId>timerwheel</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
```

and, if your code is a module, `requires dev.gmathur.timerwheel;` in its `module-info.java`.

### A request timeout

```java
// Create one timer when the application starts, and share it between all requests.
WheelTimer timer = WheelTimer.builder().tickDuration(Duration.ofMillis(10)).build();

CompletableFuture<Response> send(Query query) {
    CompletableFuture<Response> request = client.send(query);

    Timeout timeout = timer.schedule(
            () -> request.completeExceptionally(new TimeoutException()), Duration.ofSeconds(2));
    request.whenComplete((response, error) -> timeout.cancel()); // the usual case: answered in time
    return request;
}

// Close the timer when the application shuts down. Timeouts that are still pending never run.
timer.close();
```

`schedule` and `cancel` can be called from any thread and never block. `close()` (or `stop()`)
shuts the worker down and returns the timeouts that never ran.

### A periodic job

There is no "repeat" option. A periodic job is a task that schedules its next run:

```java
Runnable[] beat = new Runnable[1];
beat[0] = () -> {
    sendHeartbeat();
    timer.schedule(beat[0], Duration.ofSeconds(1));
};
timer.schedule(beat[0], Duration.ofSeconds(1));
```

### Configuration

Everything is optional.

| Builder method | Default | What it does |
|---|---|---|
| `tickDuration(Duration)` | 1 ms | The timer's resolution. Coarser ticks mean less work; pick the precision you need and no finer. |
| `engine(Supplier<TickTimer>)` | `hierarchicalWheel(64)` | The engine. It must supply a new, unused engine. |
| `executor(Executor)` | none | Where tasks run. Without one, tasks run on the worker thread and must be short. A virtual-thread executor is a good choice for slow tasks. |
| `onError(Consumer<Throwable>)` | logs via `System.Logger` | Receives exceptions thrown by tasks, and executor rejections. |
| `maxPending(long)` | unlimited | Back-pressure: `schedule` throws `RejectedExecutionException` beyond this many pending timeouts. |
| `threadFactory(ThreadFactory)` | daemon thread `timerwheel-N` | Creates the worker thread. |
| `clock(NanoClock)` | `System::nanoTime` | The time source. |

### Testing code that uses timers

Build a `ManualWheelTimer` instead and move time yourself. No sleeping, no flaky tests: an hour of
virtual time passes in microseconds, and every assertion is exact.

```java
ManualWheelTimer timer = WheelTimer.builder().tickDuration(Duration.ofMillis(10)).buildManual();
var request = withTimeout(timer, new CompletableFuture<String>(), Duration.ofSeconds(2));

timer.advance(Duration.ofMillis(1_990));
assertFalse(request.isDone());
timer.advance(Duration.ofMillis(10));
assertTrue(request.isCompletedExceptionally());
```

The manual timer shares every code path with the real one except the worker thread.

### Using an engine directly

If your program already has an event loop (a game loop, a simulation, a single-threaded server),
drive an engine yourself and skip the worker thread:

```java
TickTimer engine = TickTimer.hashedWheel(512);
engine.schedule(() -> System.out.println("five ticks later"), 5);
while (running) {
    engine.tick(); // or engine.advanceTo(targetTick)
}
```

## Guarantees

- **Never early.** A deadline is rounded up to a tick, and a task runs on the first tick at or after
  it. In practice that means up to one tick late, plus any delay from the OS, GC or other tasks.
- **Ordered.** Tasks due on the same tick run in the order they were scheduled. Tasks due on
  different ticks run in deadline order. Two cases are outside this guarantee. A timeout can run
  late, after one with a later deadline, if the thread calling `schedule` is paused before the call
  returns. And with an `executor`, tasks are *handed over* in this order, but the executor decides
  when each one runs.
- **Exactly once, or not at all.** A cancel racing with expiry has exactly one winner, decided by a
  single compare-and-set. `cancel()` returns `true` only if the task will never run.
- **Quiet after `stop()`.** Nothing is handed over to run once `stop()` returns. With an `executor`,
  tasks that were handed over earlier may still start afterwards.
- **Failures are contained.** A task that throws never stops the timer.
- **Late, not lost.** If the worker falls behind (a long GC pause, a slow task), it catches up tick
  by tick on its next pass. `stats().maxLagTicks()` tells you how far behind it ever got.

## How it works

Notable design ideas, each explained in a comment next to the code:

- **Buckets are intrusive circular lists with a sentinel** (`Bucket`, `WheelNode`). The handle you
  get back from `schedule` *is* the list node, so `cancel()` unlinks it in O(1) with no search.
- **Bucket index by bit mask.** Wheel sizes are powers of two, so `deadline & (size - 1)` replaces
  the slower `%`.
- **Rounds** (`HashedWheelTimer`). A delay longer than one lap stores how many full laps remain.
  Each tick visits one bucket, counts down the laps of the timers there, and fires those at zero.
  It walks the bucket in two passes so a task's side effects cannot disturb the walk.
- **Cascading** (`HierarchicalWheelTimer`). Level `L` buckets are `size^L` ticks wide. A timer is
  placed on the lowest level whose bucket boundaries it shares with the current time, and is moved
  down a level each time the clock crosses one of those boundaries. Placing by aligned time units
  rather than by delay keeps tasks due on the same tick in schedule order, even if one was placed
  far out and the other later and closer. Higher levels cascade first, so a timer due exactly on a
  boundary still fires on time.
- **Confinement instead of locks** (`RealTimeWheelTimer`). The engine is touched only by the worker
  thread. `schedule` hands new timeouts over through a lock-free queue; `cancel` decides the outcome
  with one compare-and-set, then queues the handle so the worker can unlink it early.
- **Ticks come from the clock, not a counter.** Tick `k` happens at `start + k * tickDuration`. The
  worker computes which tick the clock has reached and advances the engine to it, so time never drifts.
- **Sleep when idle.** With nothing scheduled the worker parks until `schedule` wakes it, instead of
  waking up every tick to find nothing to do.

## Tests

The tests are in `timerwheel/src/test/java`:

- `TickTimerContract` and `UnboundedDelayContract`: JUnit interfaces with the behaviour every engine
  promises. Each engine's test class implements them, so all four engines face the same tests.
- `DifferentialTest`: random workloads (schedules, cancels, tasks that schedule and cancel, clock
  jumps, delays near lap and level boundaries) run on each wheel and on the heap, whose event logs
  must match exactly.
- `ManualWheelTimerTest`: the real-time layer on a virtual clock: rounding, handoff, cancellation,
  stats, back-pressure, executors, errors and shutdown.
- `RealTimeWheelTimerTest`: the real worker thread: 8 threads scheduling and cancelling at once,
  cancel racing expiry, idle wake-up, stopping while busy, interrupts, virtual threads.
- `examples/`: use cases written as tests, using only the public API. Request timeouts, idle
  connections, retry with backoff, session expiry, debouncing, heartbeats and failure detection,
  and a typical production setup.

## Benchmarks

```sh
./mvnw package -DskipTests
java -jar benchmarks/target/benchmarks.jar                      # everything (takes a while)
java -jar benchmarks/target/benchmarks.jar ScheduleCancel       # one benchmark
java -jar benchmarks/target/benchmarks.jar -wi 2 -i 3 -w 1 -r 1 # a quick, rough run
```

- `ScheduleCancelBenchmark`: schedule a timeout and cancel it, with 1 thousand to 1 million timers
  already pending. This is the request-timeout workload. The clock moves on by one tick every 128
  operations, like a server that handles about 128 thousand requests a second with a 1 ms tick, so
  each score includes 1/128 of a tick.
- `TickBenchmark`: the cost of one tick with 10 thousand or 1 million long-lived timers pending.
- `WheelTimerVsScheduledExecutorBenchmark`: 4 threads scheduling and cancelling on `WheelTimer`
  against the JDK's `ScheduledThreadPoolExecutor`.

These results were measured on an Apple M4 Pro (14 cores, 48 GB) with macOS 27.3.1 and Corretto JDK
21.0.6. Each figure is the mean of 3 forks with 5 measured iterations each. A *fork* is a fresh JVM
process. "Pending" is the number of timers already waiting in the engine.

Average time per operation (lower is better):

| Benchmark | Heap | Hashed wheel | Hierarchical wheel |
|---|---|---|---|
| schedule + cancel, 1k pending | ~670 ns | ~9.8 ns | ~9.7 ns |
| schedule + cancel, 100k pending | ~670 ns | ~20 ns | ~9.7 ns |
| schedule + cancel, 1M pending | ~690 ns | ~200 ns (100 to 300) | ~10 ns |
| one tick, 10k pending | ~100 ns | ~210 ns | ~15 ns |
| one tick, 1M pending | ~690 ns | ~7.2 µs | ~51 ns |

Throughput in operations per microsecond (higher is better):

| 4 threads, schedule + cancel | `WheelTimer` | `ScheduledThreadPoolExecutor` |
|---|---|---|
| nothing else pending | ~5.9 ops/µs | ~15.4 ops/µs |
| 1M timers pending | ~7.1 ops/µs | ~4.7 ops/µs |

Three things stand out:

- **The heap pays for lazy cancellation.** *Lazy cancellation* means that a cancelled entry is only
  marked, and stays in the heap until its deadline. In this workload about 1.9 million dead entries
  build up, whatever the number of pending timers, and every operation has to work around them. The
  wheels unlink a cancelled timer at once.

  ```
  heap:   schedule -> cancel (mark) -> dead entry waits ... -> deadline: tick() discards it
  wheel:  schedule -> cancel (unlink), and nothing is left behind
  ```

- **The hashed wheel pays for its simplicity on every tick**, because it walks every timer in the
  bucket to count down rounds. With 1M timers pending, that cost also shows in its schedule + cancel
  score, which varied between 100 and 300 ns from one iteration to the next. The hierarchical wheel
  does not have this cost.
- **The JDK's executor wins while its heap is nearly empty**, by about 2.6 times, but it slows down as
  timers pile up. With 1M timers pending, `WheelTimer` is about 1.5 times faster.

## Project layout

```
pom.xml                        parent: versions, plugins, Java 21 and Maven 3.9 checks
timerwheel/                    the library (JPMS module dev.gmathur.timerwheel)
  src/main/java/.../timerwheel
    TickTimer, Timeout           engine API and the handle
    WheelTimer, ManualWheelTimer real-time API, builder and test variant
    NanoClock, TimerStats        clock abstraction, statistics record
    HeapTimer, SimpleWheelTimer, HashedWheelTimer, HierarchicalWheelTimer   engines
    RealTimeWheelTimer           worker thread, handoff, manual mode
    Bucket, WheelNode, Tasks     shared internals
  src/test/java/...            contract, differential, concurrency tests and examples
benchmarks/                    JMH benchmarks, shaded into benchmarks.jar
```

## Further reading

- George Varghese and Tony Lauck, *Hashed and Hierarchical Timing Wheels* (SOSP 1987), the paper
  all of this comes from.
- Netty's `HashedWheelTimer`, the hashed wheel with rounds.
- Yasuhiro Matsuda, *Apache Kafka, Purgatory, and Hierarchical Timing Wheels* (Confluent blog, 2015).
- Jonathan Corbet, *Reinventing the timer wheel* (LWN, 2015), on the Linux kernel's timer wheel.
