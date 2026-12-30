package reactor.core.publisher;

public abstract class Mono<T> {
    public static <T> Mono<T> just(T value) { return null; }
    public static <T> Mono<T> fromCallable(java.util.concurrent.Callable<? extends T> supplier) { return null; }
    public T block() { return null; }
}
