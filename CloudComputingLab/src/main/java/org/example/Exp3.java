package org.example;

import org.cloudsimplus.brokers.DatacenterBrokerSimple;
import org.cloudsimplus.cloudlets.Cloudlet;
import org.cloudsimplus.cloudlets.CloudletSimple;
import org.cloudsimplus.core.CloudSimPlus;
import org.cloudsimplus.datacenters.DatacenterSimple;
import org.cloudsimplus.hosts.HostSimple;
import org.cloudsimplus.resources.PeSimple;
import org.cloudsimplus.schedulers.cloudlet.CloudletScheduler;
import org.cloudsimplus.schedulers.cloudlet.CloudletSchedulerSpaceShared;
import org.cloudsimplus.schedulers.cloudlet.CloudletSchedulerTimeShared;
import org.cloudsimplus.utilizationmodels.UtilizationModelDynamic;
import org.cloudsimplus.vms.Vm;
import org.cloudsimplus.vms.VmSimple;

import java.util.ArrayList;
import java.util.List;

public class Exp3 {

    public static void main(String[] args) {
        System.out.println("========== TIME-SHARED SCHEDULING ==========");
        runSimulation(new CloudletSchedulerTimeShared(),"TIME");


        runSimulation(new CloudletSchedulerSpaceShared(), "SPACE");
    }

    private static void runSimulation(CloudletScheduler scheduler, String type) {

        // 1. Simulation
        var simulation = new CloudSimPlus();

        // 2. Host (2 PEs)
        var host = new HostSimple(4096, 10000, 1000000,
                List.of(new PeSimple(1000), new PeSimple(1000)));

        // 3. Datacenter
        var datacenter = new DatacenterSimple(simulation, List.of(host));

        // 4. Broker
        var broker = new DatacenterBrokerSimple(simulation);

        // 5. Create 1 VM
        Vm vm = new VmSimple(1000, 1);
        vm.setRam(1024).setBw(1000).setSize(10000);
        vm.setCloudletScheduler(scheduler);

        broker.submitVmList(List.of(vm));

        // 6. Create Cloudlets
        List<Cloudlet> cloudletList = new ArrayList<>();
        var utilization = new UtilizationModelDynamic(0.2);

        for (int i = 0; i < 5; i++) {
            Cloudlet cloudlet = new CloudletSimple(10000, 1, utilization);
            cloudlet.setSizes(1024);
            cloudletList.add(cloudlet);

            // Bind all to same VM
            broker.bindCloudletToVm(cloudlet, vm);
        }

        broker.submitCloudletList(cloudletList);

        // 7. Start simulation
        simulation.start();

        // 8. Results
        System.out.println("\n========== " +type+"-SHARED SCHEDULING ==========");
        System.out.printf("%-10s %-10s %-10s %-12s %-12s %-12s%n",
                "Cloudlet", "VM", "Status", "Start", "Finish", "Exec");

        broker.getCloudletFinishedList().forEach(c ->
                System.out.printf("%-10d %-10d %-10s %-12.2f %-12.2f %-12.2f%n",
                        c.getId(),
                        c.getVm().getId(),
                        c.getStatus(),
                        c.getStartTime(),
                        c.getFinishTime(),
                        c.getTotalExecutionTime())
        );
    }
}