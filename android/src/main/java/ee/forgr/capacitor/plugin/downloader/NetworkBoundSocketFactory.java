package ee.forgr.capacitor.plugin.downloader;

import android.net.Network;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import javax.net.SocketFactory;

final class NetworkBoundSocketFactory extends SocketFactory {

    private final Network network;

    NetworkBoundSocketFactory(Network network) {
        this.network = network;
    }

    private Socket bindSocket(Socket socket) throws IOException {
        try {
            network.bindSocket(socket);
            return socket;
        } catch (IOException | RuntimeException error) {
            try {
                socket.close();
            } catch (IOException closeError) {
                error.addSuppressed(closeError);
            }
            throw error;
        }
    }

    @Override
    public Socket createSocket() throws IOException {
        return bindSocket(new Socket());
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        Socket socket = bindSocket(new Socket());
        socket.connect(new java.net.InetSocketAddress(host, port));
        return socket;
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        Socket socket = bindSocket(new Socket());
        socket.bind(new java.net.InetSocketAddress(localHost, localPort));
        socket.connect(new java.net.InetSocketAddress(host, port));
        return socket;
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        Socket socket = bindSocket(new Socket());
        socket.connect(new java.net.InetSocketAddress(host, port));
        return socket;
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
        Socket socket = bindSocket(new Socket());
        socket.bind(new java.net.InetSocketAddress(localAddress, localPort));
        socket.connect(new java.net.InetSocketAddress(address, port));
        return socket;
    }
}
