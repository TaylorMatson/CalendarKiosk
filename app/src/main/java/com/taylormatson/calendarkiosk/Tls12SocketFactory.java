package com.taylormatson.calendarkiosk;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * KitKat (and earlier) often negotiate SSLv3/TLS1.0 only by default.
 * Open-Meteo and many modern APIs require TLS 1.2 — enable it explicitly.
 */
final class Tls12SocketFactory extends SSLSocketFactory {

    private static final String[] PROTOCOLS = new String[] { "TLSv1.2", "TLSv1.1", "TLSv1" };

    private final SSLSocketFactory delegate;

    private Tls12SocketFactory(SSLSocketFactory delegate) {
        this.delegate = delegate;
    }

    static void installDefault() {
        try {
            SSLContext context = SSLContext.getInstance("TLSv1.2");
            context.init(null, null, null);
            HttpsURLConnection.setDefaultSSLSocketFactory(
                    new Tls12SocketFactory(context.getSocketFactory()));
        } catch (NoSuchAlgorithmException ignored) {
            try {
                SSLContext context = SSLContext.getInstance("TLS");
                context.init(null, null, null);
                HttpsURLConnection.setDefaultSSLSocketFactory(
                        new Tls12SocketFactory(context.getSocketFactory()));
            } catch (Exception ignored2) {
                // Leave platform defaults.
            }
        } catch (KeyManagementException ignored) {
            // Leave platform defaults.
        }
    }

    private Socket patch(Socket socket) {
        if (socket instanceof SSLSocket) {
            try {
                ((SSLSocket) socket).setEnabledProtocols(PROTOCOLS);
            } catch (IllegalArgumentException ignored) {
                // Device may not support every protocol name.
            }
        }
        return socket;
    }

    @Override
    public String[] getDefaultCipherSuites() {
        return delegate.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return delegate.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket(Socket s, String host, int port, boolean autoClose)
            throws IOException {
        return patch(delegate.createSocket(s, host, port, autoClose));
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException, UnknownHostException {
        return patch(delegate.createSocket(host, port));
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
            throws IOException, UnknownHostException {
        return patch(delegate.createSocket(host, port, localHost, localPort));
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return patch(delegate.createSocket(host, port));
    }

    @Override
    public Socket createSocket(
            InetAddress address, int port, InetAddress localAddress, int localPort)
            throws IOException {
        return patch(delegate.createSocket(address, port, localAddress, localPort));
    }
}
