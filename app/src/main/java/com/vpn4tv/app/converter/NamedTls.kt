package com.vpn4tv.app.converter

import java.net.InetAddress
import java.net.Socket
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * TLS to an address with the server's [name] in it, for a name that DNS does not find: https://<address>/… with this
 * factory and the name in the Host header.
 *
 * The name given when the socket is made is not enough. Android's HTTP client then calls setHostname on the socket,
 * by reflection, with the host of the URL, and that is the address: no name goes to the server. So from 5.1.9 to
 * 5.8.9 only bell opened by its address, for it answers without a name as well; api.vpn4tv.com, which is Cloudflare,
 * and every mirror of the list end the handshake (Mi Box, 2026-12-28). A plain socket around the real one has no such
 * method, and what a newer system sets through the parameters gets the name back.
 */
internal class NamedTls(private val name: String, private val real: SSLSocketFactory) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = real.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = real.supportedCipherSuites
    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
        around(real.createSocket(s, name, port, autoClose))
    override fun createSocket(host: String, port: Int): Socket = around(real.createSocket(host, port))
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        around(real.createSocket(host, port, localHost, localPort))
    override fun createSocket(host: InetAddress, port: Int): Socket = around(real.createSocket(host, port))
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        around(real.createSocket(address, port, localAddress, localPort))

    private fun around(socket: Socket): Socket = if (socket is SSLSocket) Around(socket, name) else socket

    /** [s], and nothing the system's client could find by reflection. */
    private class Around(private val s: SSLSocket, private val name: String) : SSLSocket() {
        override fun getSupportedCipherSuites(): Array<String> = s.supportedCipherSuites
        override fun getEnabledCipherSuites(): Array<String> = s.enabledCipherSuites
        override fun setEnabledCipherSuites(suites: Array<String>) { s.enabledCipherSuites = suites }
        override fun getSupportedProtocols(): Array<String> = s.supportedProtocols
        override fun getEnabledProtocols(): Array<String> = s.enabledProtocols
        override fun setEnabledProtocols(protocols: Array<String>) { s.enabledProtocols = protocols }
        override fun getSession(): SSLSession = s.session
        override fun getHandshakeSession(): SSLSession? = s.handshakeSession
        override fun addHandshakeCompletedListener(l: HandshakeCompletedListener) = s.addHandshakeCompletedListener(l)
        override fun removeHandshakeCompletedListener(l: HandshakeCompletedListener) = s.removeHandshakeCompletedListener(l)
        override fun startHandshake() = s.startHandshake()
        override fun setUseClientMode(mode: Boolean) { s.useClientMode = mode }
        override fun getUseClientMode(): Boolean = s.useClientMode
        override fun setNeedClientAuth(need: Boolean) { s.needClientAuth = need }
        override fun getNeedClientAuth(): Boolean = s.needClientAuth
        override fun setWantClientAuth(want: Boolean) { s.wantClientAuth = want }
        override fun getWantClientAuth(): Boolean = s.wantClientAuth
        override fun setEnableSessionCreation(flag: Boolean) { s.enableSessionCreation = flag }
        override fun getEnableSessionCreation(): Boolean = s.enableSessionCreation

        override fun getSSLParameters(): SSLParameters = s.sslParameters
        override fun setSSLParameters(params: SSLParameters) {
            // The name again, if the caller has put the address in its place; Android 7 is the first to have it here.
            if (android.os.Build.VERSION.SDK_INT >= 24) {
                params.serverNames = listOf(javax.net.ssl.SNIHostName(name))
            }
            s.sslParameters = params
        }

        override fun getInputStream() = s.inputStream
        override fun getOutputStream() = s.outputStream
        override fun close() = s.close()
        override fun setSoTimeout(timeout: Int) { s.soTimeout = timeout }
        override fun getSoTimeout(): Int = s.soTimeout
        override fun setTcpNoDelay(on: Boolean) { s.tcpNoDelay = on }
        override fun getTcpNoDelay(): Boolean = s.tcpNoDelay
        override fun setKeepAlive(on: Boolean) { s.keepAlive = on }
        override fun getKeepAlive(): Boolean = s.keepAlive
        override fun isClosed(): Boolean = s.isClosed
        override fun isConnected(): Boolean = s.isConnected
        override fun isBound(): Boolean = s.isBound
        override fun isInputShutdown(): Boolean = s.isInputShutdown
        override fun isOutputShutdown(): Boolean = s.isOutputShutdown
        override fun shutdownInput() = s.shutdownInput()
        override fun shutdownOutput() = s.shutdownOutput()
        override fun getInetAddress(): InetAddress? = s.inetAddress
        override fun getPort(): Int = s.port
        override fun getLocalAddress(): InetAddress? = s.localAddress
        override fun getLocalPort(): Int = s.localPort
        override fun getRemoteSocketAddress(): java.net.SocketAddress? = s.remoteSocketAddress
        override fun getLocalSocketAddress(): java.net.SocketAddress? = s.localSocketAddress
        override fun toString(): String = "$name over $s"
    }
}
