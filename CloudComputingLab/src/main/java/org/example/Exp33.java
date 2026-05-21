package org.example;

import org.cloudsimplus.brokers.DatacenterBrokerSimple;
import org.cloudsimplus.cloudlets.CloudletSimple;
import org.cloudsimplus.core.CloudSimPlus;
import org.cloudsimplus.datacenters.DatacenterSimple;
import org.cloudsimplus.hosts.HostSimple;
import org.cloudsimplus.resources.Pe;
import org.cloudsimplus.resources.PeSimple;
import org.cloudsimplus.schedulers.cloudlet.CloudletSchedulerSpaceShared;
import org.cloudsimplus.schedulers.cloudlet.CloudletSchedulerTimeShared;
import org.cloudsimplus.utilizationmodels.UtilizationModelDynamic;
import org.cloudsimplus.utilizationmodels.UtilizationModelFull;
import org.cloudsimplus.vms.VmSimple;

import java.util.ArrayList;
import java.util.List;

public class Exp33 {

    private static final int    CLOUDLET_LEN  = 10000;
    private static final int    CLOUDLET_PES  = 1;
    private static final int    NUM_CLOUDLETS = 4;
    private static final int    VM_MIPS       = 1000;
    private static final int    VM_PES        = 2;
    private static final double CLOUDLET_UTILIZATION = 0.25;

    public static void main(String[] args) {

        System.out.println("\n========== EXPERIMENT 3: Time-Shared vs Space-Shared VM Scheduling ==========");

        runSimulation("TIME-SHARED",  new CloudletSchedulerTimeShared());
        runSimulation("SPACE-SHARED", new CloudletSchedulerSpaceShared());
    }

    private static void runSimulation(String label, Object scheduler) {
        var simulation = new CloudSimPlus();

        // 1. Create Host
        List<Pe> peList = new ArrayList<>();
        for (int i = 0; i < VM_PES; i++) {
            peList.add(new PeSimple(VM_MIPS));
        }
        var host = new HostSimple(4096, 100000, 100000, peList);

        // 2. Create Datacenter
        new DatacenterSimple(simulation, List.of(host));

        // 3. Create Broker
        var broker = new DatacenterBrokerSimple(simulation);

        // 4. Create VM with given scheduler
        var vm = new VmSimple(VM_MIPS, VM_PES);
        vm.setRam(2048).setBw(10000).setSize(50000);
        if (scheduler instanceof CloudletSchedulerTimeShared) {
            vm.setCloudletScheduler(new CloudletSchedulerTimeShared());
        } else {
            vm.setCloudletScheduler(new CloudletSchedulerSpaceShared());
        }
        broker.submitVm(vm);

        // 5. Create Cloudlets
        var cloudletList = new ArrayList<CloudletSimple>();
        for (int i = 0; i < NUM_CLOUDLETS; i++) {
            var cloudlet = new CloudletSimple(CLOUDLET_LEN, CLOUDLET_PES);
            cloudlet.setUtilizationModelCpu(new UtilizationModelFull());
            cloudlet.setUtilizationModelRam(new UtilizationModelDynamic(0));
            cloudlet.setUtilizationModelBw(new UtilizationModelDynamic(0));
            cloudlet.setSizes(1024);
            cloudletList.add(cloudlet);
        }
        broker.submitCloudletList(cloudletList);

        // 6. Start simulation
        simulation.start();

        // 7. Print results
        System.out.println("\n---------- " + label + " Results ----------");
        System.out.printf("%-10s %-10s %-12s %-12s %-10s%n",
                "Cloudlet", "Status", "Start Time", "Finish Time", "Exec Time");
        broker.getCloudletFinishedList().forEach(c ->
                System.out.printf("%-10d %-10s %-12.2f %-12.2f %-10.2f%n",
                        c.getId(), c.getStatus(),
                        c.getStartTime(), c.getFinishTime(),
                        c.getTotalExecutionTime())
        );

        double avgFinish = broker.getCloudletFinishedList()
                .stream()
                .mapToDouble(c -> c.getFinishTime())
                .average().orElse(0);
        System.out.printf("Average Finish Time: %.2f seconds%n", avgFinish);
    }
}