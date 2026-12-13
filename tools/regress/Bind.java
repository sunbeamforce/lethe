// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
import com.sunbeamforce.lethe.server.LetheServer;
import java.net.InetAddress;

/**
 * Starts a Lethe server on all interfaces OF ITS OWN CONTAINER. Lethe has no authentication (`trust`), so this class must only ever run inside a container on a
 * private container network with no published ports (tools/regress/run.py arranges exactly that and nothing else).
 */
public class Bind {
    public static void main(String[] args) throws Exception {
        LetheServer server = new LetheServer(Integer.parseInt(args[0]), InetAddress.getByName("0.0.0.0"), true);
        System.out.println("LISTENING " + server.getJdbcUrl());
        Thread.currentThread().join();
    }
}
