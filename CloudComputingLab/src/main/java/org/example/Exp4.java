package org.example;

import org.cloudsimplus.brokers.DatacenterBrokerSimple;
import org.cloudsimplus.builders.tables.CloudletsTableBuilder;
import org.cloudsimplus.cloudlets.Cloudlet;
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
import org.cloudsimplus.vms.Vm;
import org.cloudsimplus.vms.VmSimple;

import java.util.ArrayList;
import java.util.List;

public class Exp4 {

    private static final int  HOST_PES        = 8;
    private static final long HOST_MIPS       = 1000;
    private static final long HOST_RAM        = 8192;
    private static final long HOST_BW         = 10000;
    private static final long HOST_STORAGE    = 100_000;

    // VM has 2 PEs — this is the bottleneck
    private static final int  VM_PES          = 2;
    private static final long VM_MIPS         = 1000;
    private static final long VM_RAM          = 2048;
    private static final long VM_BW           = 1000;
    private static final long VM_SIZE         = 10000;

    // 6 cloudlets > 2 PEs → forces queuing in SpaceShared
    private static final int  CLOUDLET_COUNT  = 6;
    private static final long CLOUDLET_LENGTH = 2000; // MI
    private static final int  CLOUDLET_PES    = 1;    // each needs 1 PE

    public static void main(String[] args) {
        System.out.println("=".repeat(65));
        System.out.println("  EXPERIMENT 4 — Time-Shared vs Space-Shared Scheduling");
        System.out.println("  VM PEs: " + VM_PES + "  |  Cloudlets: " + CLOUDLET_COUNT);
        System.out.println("=".repeat(65));

        System.out.println("\n>>> Simulation A: CloudletSchedulerTimeShared");
        System.out.println("    All " + CLOUDLET_COUNT + " cloudlets run concurrently, sharing " + VM_PES + " PEs\n");
        runSimulation("TimeShared", false);

        System.out.println("\n>>> Simulation B: CloudletSchedulerSpaceShared");
        System.out.println("    Only " + VM_PES + " cloudlets run at a time — rest queue (batch by batch)\n");
        runSimulation("SpaceShared", true);
    }

    private static void runSimulation(String label, boolean spaceShared) {
        CloudSimPlus sim = new CloudSimPlus();

        List<Pe> peList = new ArrayList<>();
        for (int i = 0; i < HOST_PES; i++) {
            peList.add(new PeSimple(HOST_MIPS));
        }

        HostSimple host = new HostSimple(HOST_RAM, HOST_BW, HOST_STORAGE, peList);
        new DatacenterSimple(sim, List.of(host));

        DatacenterBrokerSimple broker = new DatacenterBrokerSimple(sim);

        Vm vm = new VmSimple(VM_MIPS, VM_PES)
                .setRam(VM_RAM)
                .setBw(VM_BW)
                .setSize(VM_SIZE)
                .setCloudletScheduler(
                        spaceShared
                                ? new CloudletSchedulerSpaceShared()
                                : new CloudletSchedulerTimeShared()
                );
        broker.submitVm(vm);

        List<Cloudlet> cloudlets = new ArrayList<>();
        for (int i = 0; i < CLOUDLET_COUNT; i++) {
            long length = CLOUDLET_LENGTH + (i * 200L);
            Cloudlet c = new CloudletSimple(CLOUDLET_LENGTH, CLOUDLET_PES)
                    .setUtilizationModelCpu(new UtilizationModelFull())
                    .setUtilizationModelRam(new UtilizationModelDynamic(0.1))
                    .setUtilizationModelBw(new UtilizationModelDynamic(0.1));
            cloudlets.add(c);
        }
        broker.submitCloudletList(cloudlets);

        sim.start();

        System.out.printf("--- %s Results ---%n", label);
        new CloudletsTableBuilder(broker.getCloudletFinishedList()).build();

        // Print per-cloudlet start/finish to clearly show batching
        System.out.println("  Cloudlet execution order:");
        broker.getCloudletFinishedList().stream()
                .sorted((a, b) -> Double.compare(a.getStartTime(), b.getStartTime()))
                .forEach(c -> System.out.printf(
                        "    Cloudlet %d → Start: %5.2fs  Finish: %5.2fs  ExecTime: %5.2fs%n",
                        c.getId(), c.getStartTime(), c.getFinishTime(), c.getTotalExecutionTime()
                ));

        double makespan = broker.getCloudletFinishedList().stream()
                .mapToDouble(Cloudlet::getFinishTime).max().orElse(0);
        double avgFinish = broker.getCloudletFinishedList().stream()
                .mapToDouble(Cloudlet::getFinishTime).average().orElse(0);

        System.out.printf("%n  Scheduler  : %s%n", label);
        System.out.printf("  Makespan   : %.2f s%n", makespan);
        System.out.printf("  Avg finish : %.2f s%n%n", avgFinish);
    }
}