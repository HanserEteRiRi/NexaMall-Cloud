package com.nexamall.trade;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import javax.management.ObjectName;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

import com.sun.tools.attach.VirtualMachine;

// JaCoCo shutdown hooks do not run on a forced exit or Windows TerminateProcess.
record ChildCoverage(Path snapshot) {
    static ChildCoverage configure(List<String> command, String service) throws IOException {
        String target = System.getProperty("coverage.target");
        if (target == null) return new ChildCoverage(null);
        Path directory = Files.createDirectories(Path.of(target, "coverage"));
        String id = service + "-" + UUID.randomUUID();
        command.add(1, "-javaagent:" + Path.of(target, "tools/agent.jar")
                + "=includes=com.nexamall.*,jmx=true,append=false,sessionid=" + id
                + ",destfile=" + directory.resolve(id + ".exec"));
        return new ChildCoverage(directory.resolve(id + "-snapshot.exec"));
    }

    void snapshot(Process process) {
        if (snapshot == null) return;
        // Only attach to our own child. No public JMX or JaCoCo listener.
        try {
            var vm = VirtualMachine.attach(Long.toString(process.pid()));
            String address;
            try {
                address = vm.startLocalManagementAgent();
            } finally {
                vm.detach();
            }
            try (var connector = JMXConnectorFactory.connect(new JMXServiceURL(address))) {
                var server = connector.getMBeanServerConnection();
                var data = (byte[]) server.invoke(new ObjectName("org.jacoco:type=Runtime"),
                        "getExecutionData", new Object[]{false}, new String[]{"boolean"});
                Files.write(snapshot, data);
                System.out.println("coverage-snapshot " + snapshot.getFileName() + " bytes=" + data.length);
            }
        } catch (Exception failure) {
            // Always let the original fault injection and database assertions run.
            System.err.println("coverage-missing " + snapshot.getFileName() + " " + failure);
        }
    }
}
