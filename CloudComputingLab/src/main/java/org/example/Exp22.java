package org.example;

import org.cloudsimplus.brokers.DatacenterBrokerSimple;
import org.cloudsimplus.cloudlets.CloudletSimple;
import org.cloudsimplus.core.CloudSimPlus;
import org.cloudsimplus.datacenters.DatacenterSimple;
import org.cloudsimplus.hosts.HostSimple;
import org.cloudsimplus.resources.Pe;
import org.cloudsimplus.resources.PeSimple;
import org.cloudsimplus.schedulers.cloudlet.CloudletSchedulerTimeShared;
import org.cloudsimplus.vms.VmSimple;
import org.cloudsimplus.utilizationmodels.UtilizationModelFull;
import org.cloudsimplus.utilizationmodels.UtilizationModelDynamic;

import java.util.ArrayList;
import java.util.List;

public class Exp22 {

    private static final int NUM_VMS       = 3;
    private static final int NUM_CLOUDLETS = 6;
    private static final int VM_MIPS       = 1000;
    private static final int VM_PES        = 1;
    private static final int CLOUDLET_LEN  = 10000;
    private static final int CLOUDLET_PES  = 1;

    public static void main(String[] args) {
        var simulation = new CloudSimPlus();

        // 1. Create Host with enough PEs for all VMs
        List<Pe> peList = new ArrayList<>();
        for (int i = 0; i < NUM_VMS; i++) {
            peList.add(new PeSimple(VM_MIPS));
        }
        var host = new HostSimple(4096, 100000, 100000, peList);

        // 2. Create Datacenter
        new DatacenterSimple(simulation, List.of(host));

        // 3. Create Broker
        var broker = new DatacenterBrokerSimple(simulation);

        // 4. Create VMs with TimeShared scheduler
        var vmList = new ArrayList<VmSimple>();
        for (int i = 0; i < NUM_VMS; i++) {
            var vm = new VmSimple(VM_MIPS, VM_PES);
            vm.setRam(512).setBw(1000).setSize(10000);
            vm.setCloudletScheduler(new CloudletSchedulerTimeShared());
            vmList.add(vm);
        }
        broker.submitVmList(vmList);

        // 5. Create Cloudlets — let broker distribute automatically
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
        System.out.println("\n========== EXPERIMENT 2 RESULTS ==========");
        System.out.printf("%-10s %-10s %-10s %-12s %-12s %-10s%n",
                "Cloudlet", "Status", "VM", "Start Time", "Finish Time", "Exec Time");
        broker.getCloudletFinishedList().forEach(c ->
                System.out.printf("%-10d %-10s %-10d %-12.2f %-12.2f %-10.2f%n",
                        c.getId(), c.getStatus(), c.getVm().getId(),
                        c.getStartTime(), c.getFinishTime(), c.getTotalExecutionTime())
        );

        // 8. Print summary
        System.out.println("\n========== SUMMARY ==========");
        System.out.println("Total VMs         : " + NUM_VMS);
        System.out.println("Total Cloudlets   : " + NUM_CLOUDLETS);
        System.out.println("Cloudlets finished: " + broker.getCloudletFinishedList().size());
        System.out.printf("Avg Exec Time     : %.2f seconds%n",
                broker.getCloudletFinishedList()
                        .stream()
                        .mapToDouble(c -> c.getTotalExecutionTime())
                        .average()
                        .orElse(0));
    }
}