package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.testFramework.fixtures.CodeInsightTestFixture

/**
 * A client chain shaped like apache/dolphinscheduler's (`MonitorServiceImpl.fetchHeartbeat`, phase 4i-1):
 * `Clients.withService(MetadataService.class).withHost(address).getServerMetadata()`. `withService` returns a builder
 * class nested in `Clients`; `withHost` is called on that builder and returns the service interface (a proxy made at run
 * time); the interface is marked `@RpcService` and its method `@RpcMethod`, so the last call crosses the network. The
 * implementation is the code that runs on the other server.
 */
object RpcShop {

    const val MONITOR_FETCH = "shop.Monitor.fetch"
    const val WITH_HOST = "shop.Clients.ProxyBuilder#withHost(String)"
    const val SERVER_METADATA = "shop.MetadataServiceImpl#getServerMetadata()"

    fun add(fixture: CodeInsightTestFixture) {
        fun file(path: String, code: String) {
            fixture.addFileToProject(path, code.trimIndent())
        }
        file("shop/RpcService.java", "package shop; public @interface RpcService {}")
        file("shop/RpcMethod.java", "package shop; public @interface RpcMethod {}")
        file("shop/Heartbeat.java", "package shop; public class Heartbeat {}")
        file("shop/Proxies.java", "package shop; public class Proxies { public static <T> T make(String host, Class<T> type) { return null; } }")
        file(
            "shop/Clients.java",
            """
            package shop;
            public class Clients {
                public static <T> ProxyBuilder<T> withService(Class<T> type) { return new ProxyBuilder<>(type); }
                public static class ProxyBuilder<T> {
                    private final Class<T> type;
                    public ProxyBuilder(Class<T> type) { this.type = type; }
                    public T withHost(String host) { return Proxies.make(host, type); }
                }
            }
            """,
        )
        file("shop/MetadataService.java", "package shop; @RpcService public interface MetadataService { @RpcMethod Heartbeat getServerMetadata(); }")
        file(
            "shop/MetadataServiceImpl.java",
            """
            package shop;
            public class MetadataServiceImpl implements MetadataService {
                public Heartbeat getServerMetadata() { return beat(); }
                private Heartbeat beat() { return new Heartbeat(); }
            }
            """,
        )
        file(
            "shop/Monitor.java",
            """
            package shop;
            public class Monitor {
                public Heartbeat fetch(String address) {
                    return Clients.withService(MetadataService.class).withHost(address).getServerMetadata();
                }
            }
            """,
        )
    }
}
