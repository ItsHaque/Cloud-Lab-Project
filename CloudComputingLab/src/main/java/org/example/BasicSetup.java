package org.example;

import org.cloudsimplus.brokers.DatacenterBrokerSimple;
import org.cloudsimplus.cloudlets.CloudletSimple;
import org.cloudsimplus.core.CloudSimPlus;
import org.cloudsimplus.datacenters.DatacenterSimple;
import org.cloudsimplus.hosts.HostSimple;
import org.cloudsimplus.resources.PeSimple;
import org.cloudsimplus.vms.VmSimple;
import org.cloudsimplus.utilizationmodels.UtilizationModelFull;

import java.util.List;

public class BasicSetup {
    public static void main(String[] args) {
        // 1. Create simulation
        var simulation = new CloudSimPlus();

        // 2. Create Host (physical machine)
        var host = new HostSimple(2048, 10000, 100000,
                List.of(new PeSimple(1000)));

        // 3. Create Datacenter
        var datacenter = new DatacenterSimple(simulation, List.of(host));

        // 4. Create Broker
        var broker = new DatacenterBrokerSimple(simulation);

        // 5. Create VM
        var vm = new VmSimple(1000, 1);
        vm.setRam(512).setBw(1000).setSize(10000);
        broker.submitVm(vm);

        // 6. Create Cloudlet (task)
        var cloudlet = new CloudletSimple(10000, 1, new UtilizationModelFull());
        cloudlet.setSizes(1024);
        broker.submitCloudlet(cloudlet);

        // 7. Start simulation
        simulation.start();

        // 8. Print results
        System.out.println("\n========== EXPERIMENT 1 RESULTS ==========");
        System.out.printf("%-10s %-10s %-10s %-12s %-12s %-10s%n",
                "Cloudlet", "Status", "VM", "Start Time", "Finish Time", "Exec Time");
        broker.getCloudletFinishedList().forEach(c ->
                System.out.printf("%-10d %-10s %-10d %-12.2f %-12.2f %-10.2f%n",
                        c.getId(), c.getStatus(), c.getVm().getId(),
                        c.getStartTime(), c.getFinishTime(), c.getTotalExecutionTime())
        );
    }
}