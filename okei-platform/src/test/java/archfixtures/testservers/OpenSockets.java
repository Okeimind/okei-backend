package archfixtures.testservers;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import javax.net.ServerSocketFactory;

/** Iscas: soquetes de servidor sem endereço, que escutam em todas as interfaces. */
public class OpenSockets {

  void open(ServerSocketFactory factory) throws IOException {
    new ServerSocket(0).close();
    new ServerSocket(0, 50).close();
    factory.createServerSocket(0).close();
    new ServerSocket().bind(new InetSocketAddress(0));
  }

  void openByFullName(ServerSocket taken) throws IOException {
    new java.net.ServerSocket(0).close();
    new ServerSocket().bind(new java.net.InetSocketAddress(0));
    new ServerSocket(taken.getLocalPort()).close();
  }

  /** Controle: estes têm o endereço. */
  void onLoopback(ServerSocketFactory factory) throws IOException {
    InetAddress loopback = InetAddress.getLoopbackAddress();
    new ServerSocket(0, 50, loopback).close();
    factory.createServerSocket(0, 50, loopback).close();
    new ServerSocket().bind(new InetSocketAddress(loopback, 0));
  }
}
