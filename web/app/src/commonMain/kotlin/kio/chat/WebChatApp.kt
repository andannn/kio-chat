package kio.chat

import io.ktor.http.*
import kio.async.io.ServerSocket
import kio.async.io.getEnv
import kio.chat.domain.MockRepositoryImpl
import kio.chat.domain.Repository
import kio.chat.page.chatMainPage
import kio.chat.util.Config
import kio.chat.util.Env
import kio.http.*
import kio.postgres.conn.PgConnectionPool
import kio.postgres.conn.openPgConnection
import kio.tls.pem
import kio.tls.withServerTls
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

private val DATA_SOURCE = DataSourceType.PRODUCTION

suspend fun CoroutineScope.chatApp(serverSocket: ServerSocket) {
    val env = loadEnv()

    setupServer(dataSource = DATA_SOURCE, serverSocket, env) { repo ->
        context(repo) {
            inject(
                CallId { Uuid.random().toString() },
                LoggerInterceptor()
            ) {
                chatLoginRoutes()
                passkeyAuthPublicRoutes()

                get("/app/version") { call ->
                    call.respondText(
                        Json.encodeToString(Config.ANDROID_APP_VERSION),
                        contentType = ContentType.Application.Json,
                        configHeaders = { append(HttpHeaders.CacheControl, "no-store") },
                    )
                }

                inject(AuthSession()) {
                    passkeyAuthProtectedRoutes()
                    get("/") { call -> call.chatMainPage() }
                    roomRoute()
                    websocket("/events") { c -> c.handleObserveUserEvent() }

                    staticResource(
                        remotePath = "/attachments",
                        basePackage = "data/uploads",
                        configHeaders = { path ->
                            append(HttpHeaders.CacheControl, "public, max-age=31536000, immutable")
                            if (path.parent?.name == "file") {
                                append(HttpHeaders.ContentDisposition, "attachment")
                                append("X-Content-Type-Options", "nosniff")
                            }
                        }
                    )
                }

                staticResource(
                    remotePath = "/downloads",
                    basePackage = Config.APK_DOWNLOAD_DIRECTORY,
                    index = null,
                    configHeaders = {
                        append(HttpHeaders.CacheControl, "no-cache")
                        append(HttpHeaders.ContentDisposition, "attachment; filename=\"kio-chat.apk\"")
                    },
                )

                staticResource(
                    remotePath = "/",
                    basePackage = "resource",
                    configHeaders = {
//                        append(HttpHeaders.CacheControl, "public, max-age=31536000, immutable")
                    }
                )
            }
        }
    }
}

private enum class DataSourceType {
    MOCK,
    LOCAL_DB,
    PRODUCTION
}

private suspend fun CoroutineScope.setupServer(
    dataSource: DataSourceType,
    serverSocket: ServerSocket, env: Env,
    block: suspend Route.(Repository) -> Unit
) {
    when (dataSource) {
        DataSourceType.MOCK -> {
            httpServer(
                serverSocket = serverSocket,
                loggingBackEnd = AsyncLoggingBackEnd(this, enableTrace = true),
            ) {
                block(MockRepositoryImpl())
            }
        }

        DataSourceType.LOCAL_DB -> {
            val pool = createPgPool(env)
            try {
                val repo = Repository(pool)
                val watchJob = with (repo) { startWatchingMessageEvent() }
                httpServer(
                    serverSocket = serverSocket,
                    loggingBackEnd = AsyncLoggingBackEnd(this, enableTrace = true),
                ) { block(repo) }
                watchJob.join()
            } finally {
                withContext(kotlinx.coroutines.NonCancellable) { pool.close() }
            }
        }

        DataSourceType.PRODUCTION -> {
            val pool = createPgPool(env)
            try {
                val repo = Repository(pool)
                val watchJob = with (repo) { startWatchingMessageEvent() }
                httpServer(
                    serverSocket = serverSocket,
                    loggingBackEnd = AsyncLoggingBackEnd(this, enableTrace = false),
                    connectionWrapper = {
                        withServerTls(
                            env.tlsCert.pem,
                            env.tlsKey.pem,
                            supportAlpnProtocols = listOf("h2", "http/1.1")
                        )
                    },
                ) { block(repo) }
                watchJob.join()
            } finally {
                withContext(kotlinx.coroutines.NonCancellable) { pool.close() }
            }
        }
    }
}

private fun loadEnv() = Env(
    postgresHost = getEnv("POSTGRES_HOST") ?: "127.0.0.1",
    postgresPort = getEnv("POSTGRES_PORT")?.toIntOrNull() ?: 5432,
    postgresUser = getEnv("POSTGRES_USER") ?: "postgres",
    postgresPassword = getEnv("POSTGRES_PASSWORD") ?: "",
    postgresDatabase = getEnv("POSTGRES_DB") ?: "kio_chat",
    tlsCert = getEnv("TLS_CERT") ?: "",
    tlsKey = getEnv("TLS_KEY") ?: "",
)

private fun CoroutineScope.createPgPool(env: Env): PgConnectionPool {
    return PgConnectionPool(3) {
        openPgConnection(
            env.postgresHost,
            env.postgresPort,
            env.postgresUser,
            env.postgresPassword,
            env.postgresDatabase,
        )
    }
}

private fun LoggerInterceptor(): CallInterceptor = CallInterceptor { context, proceed ->
    val newLogger = currentLoggingBackend().newLogger("Call", mapOf("CallId" to currentCallId()))
    withContext(CoroutineLogger(newLogger)) {
        proceed(context)
    }
}
