package org.example;

import org.cloudsimplus.brokers.DatacenterBrokerSimple;
import org.cloudsimplus.builders.tables.CloudletsTableBuilder;
import org.cloudsimplus.cloudlets.Cloudlet;
import org.cloudsimplus.cloudlets.CloudletSimple;
import org.cloudsimplus.core.CloudSimPlus;
import org.cloudsimplus.datacenters.Datacenter;
import org.cloudsimplus.datacenters.DatacenterSimple;
import org.cloudsimplus.hosts.Host;
import org.cloudsimplus.hosts.HostSimple;
import org.cloudsimplus.resources.Pe;
import org.cloudsimplus.resources.PeSimple;
import org.cloudsimplus.schedulers.cloudlet.CloudletSchedulerSpaceShared;
import org.cloudsimplus.schedulers.cloudlet.CloudletSchedulerTimeShared;
import org.cloudsimplus.schedulers.vm.VmSchedulerSpaceShared;
import org.cloudsimplus.schedulers.vm.VmSchedulerTimeShared;
import org.cloudsimplus.utilizationmodels.UtilizationModelDynamic;
import org.cloudsimplus.utilizationmodels.UtilizationModelFull;
import org.cloudsimplus.vms.Vm;
import org.cloudsimplus.vms.VmSimple;

import java.util.ArrayList;
import java.util.List;

/**
 * Experiment 5 — Multiple Datacenters
 *
 * Creates 2 datacenters (DC1 and DC2) and submits cloudlets
 * through a single broker. Observe which datacenter each
 * cloudlet/VM is assigned to.
 *
 * Architecture:
 *   DC1 — 2 hosts, each with 4 PEs @ 1000 MIPS  →  3 VMs
 *   DC2 — 2 hosts, each with 4 PEs @ 1000 MIPS  →  3 VMs
 *   Broker submits 6 VMs + 12 cloudlets
 *
 * The broker (DatacenterBrokerSimple) places VMs in the first
 * datacenter with enough free resources, then schedules
 * cloudlets on those VMs — so cloudlets split naturally
 * across DC1 and DC2.
 */
public class Exp5 {

    private static final int    HOSTS_PER_DC   = 2;
    private static final int    HOST_PES       = 4;
    private static final long   HOST_MIPS      = 1_000;
    private static final long   HOST_RAM       = 8_192;   // MB
    private static final long   HOST_BW        = 10_000;  // Mbps
    private static final long   HOST_STORAGE   = 500_000; // MB

    private static final int    VMS_PER_DC     = 5;
    private static final int    VM_PES         = 2;
    private static final long   VM_MIPS        = 500;
    private static final long   VM_RAM         = 1_024;
    private static final long   VM_BW          = 1_000;
    private static final long   VM_SIZE        = 10_000;

    private static final int    CLOUDLETS      = 24;
    private static final long   CLOUDLET_LEN   = 10_000; // MI
    private static final int    CLOUDLET_PES   = 1;

    public static void main(String[] args) {
        new Exp5().run();
    }

    private void run() {
        CloudSimPlus simulation = new CloudSimPlus();

        // Create two datacenters
        Datacenter dc1 = createDatacenter(simulation);
        Datacenter dc2 = createDatacenter(simulation);

        // Single broker routes VMs and cloudlets across both DCs
        DatacenterBrokerSimple broker = new DatacenterBrokerSimple(simulation);

        // Submit VMs for both datacenters (broker fills DC1 first, then DC2)
        List<Vm> vmList = createVms(VMS_PER_DC * 2);
        broker.submitVmList(vmList);

        // Submit all cloudlets — broker binds them to VMs automatically
        List<Cloudlet> cloudletList = createCloudlets();
        broker.submitCloudletList(cloudletList);

        simulation.start();

        System.out.println("\n========== Cloudlet Results ==========");
        new CloudletsTableBuilder(broker.getCloudletFinishedList()).build();

        System.out.println("\n========== VM-to-Datacenter Mapping ==========");
        for (Vm vm : broker.getVmCreatedList()) {
            System.out.printf("VM #%-3d  ->  Datacenter #%d  (Host #%d)%n",
                    vm.getId(),
                    vm.getHost().getDatacenter().getId(),
                    vm.getHost().getId());
        }
    }

    private Datacenter createDatacenter(CloudSimPlus simulation) {
        List<Host> hostList = new ArrayList<>();
        for (int i = 0; i < HOSTS_PER_DC; i++) {
            List<Pe> peList = new ArrayList<>();
            for (int j = 0; j < HOST_PES; j++) {
                peList.add(new PeSimple(HOST_MIPS));
            }
            Host host = new HostSimple(HOST_RAM, HOST_BW, HOST_STORAGE, peList);
            host.setVmScheduler(new VmSchedulerSpaceShared());
            hostList.add(host);
        }
        return new DatacenterSimple(simulation, hostList);
    }

    private List<Vm> createVms(int count) {
        List<Vm> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(new VmSimple(VM_MIPS, VM_PES)
                    .setRam(VM_RAM)
                    .setBw(VM_BW)
                    .setSize(VM_SIZE)
                    .setCloudletScheduler(new CloudletSchedulerSpaceShared()));
        }
        return list;
    }

    private List<Cloudlet> createCloudlets() {
        List<Cloudlet> list = new ArrayList<>();
        for (int i = 0; i < CLOUDLETS; i++) {
            Cloudlet cl = new CloudletSimple(CLOUDLET_LEN, CLOUDLET_PES);
            cl.setUtilizationModelCpu(new UtilizationModelFull());
            cl.setUtilizationModelRam(new UtilizationModelDynamic(0.1));
            cl.setUtilizationModelBw(new UtilizationModelDynamic(0.1));
            list.add(cl);
        }
        return list;
    }
}