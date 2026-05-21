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
import org.cloudsimplus.utilizationmodels.UtilizationModelDynamic;
import org.cloudsimplus.utilizationmodels.UtilizationModelFull;
import org.cloudsimplus.vms.Vm;
import org.cloudsimplus.vms.VmSimple;
import org.cloudsimplus.allocationpolicies.VmAllocationPolicySimple;
import org.cloudsimplus.listeners.VmHostEventInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Experiment 6 — VM Migration Simulation
 *
 * Goal    : Simulate moving a VM from an overloaded host to another host.
 * Concept : VmAllocationPolicySimple, host overloading, migration triggers.
 * Observe : "Migration started" and "Migration finished" log messages produced
 *           by CloudSim Plus listeners attached to each VM.
 *
 * Topology
 * --------
 *   Host 0  – 2 PEs, 2 GB RAM, intentionally undersized so it becomes overloaded
 *   Host 1  – 4 PEs, 4 GB RAM, has spare capacity to receive the migrated VM
 *
 *   VM 0    – 1 PE, 512 MB RAM  → initially placed on Host 0
 *   VM 1    – 1 PE, 512 MB RAM  → initially placed on Host 0  (overloads it)
 *   VM 2    – 1 PE, 512 MB RAM  → initially placed on Host 1
 *
 * Migration is triggered manually (via host.addMigratingInVm) because the
 * default VmAllocationPolicySimple does NOT auto-migrate.  The manual trigger
 * is the correct teaching pattern when demonstrating the migration API without
 * a custom allocation policy.
 */
public class Exp66 {

    // ── Simulation constants ─────────────────────────────────────────────────
    private static final int    SCHEDULING_INTERVAL = 5;   // seconds between resource updates

    // Host specs
    private static final long   HOST0_PES     = 2;
    private static final long   HOST0_RAM_MB  = 2_048;
    private static final long   HOST0_BW_MBPS = 1_000;
    private static final long   HOST0_STOR_MB = 50_000;

    private static final long   HOST1_PES     = 4;
    private static final long   HOST1_RAM_MB  = 4_096;
    private static final long   HOST1_BW_MBPS = 10_000;
    private static final long   HOST1_STOR_MB = 100_000;

    // VM specs (all VMs are identical for clarity)
    private static final long   VM_PES    = 1;
    private static final long   VM_RAM_MB = 512;
    private static final long   VM_BW     = 500;
    private static final long   VM_STOR   = 10_000;
    private static final long   VM_MIPS   = 1_000;

    // Cloudlet specs
    private static final long   CLOUDLET_LENGTH = 20_000; // MI
    private static final long   CLOUDLET_PES    = 1;

    // ── Entry point ──────────────────────────────────────────────────────────
    public static void main(String[] args) {
        new Exp66().run();
    }

    private void run() {
        System.out.println("=".repeat(65));
        System.out.println("   Experiment 6 — VM Migration Simulation");
        System.out.println("=".repeat(65));

        // 1. Bootstrap CloudSim Plus
        final CloudSimPlus simulation = new CloudSimPlus();

        // 2. Create hosts
        final Host host0 = createHost(HOST0_PES, HOST0_RAM_MB, HOST0_BW_MBPS, HOST0_STOR_MB);
        final Host host1 = createHost(HOST1_PES, HOST1_RAM_MB, HOST1_BW_MBPS, HOST1_STOR_MB);

        final List<Host> hostList = List.of(host0, host1);

        // 3. Create datacenter with VmAllocationPolicySimple
        final Datacenter datacenter = new DatacenterSimple(simulation, hostList, new PinningVmAllocationPolicy(host0, host1));
        datacenter.setSchedulingInterval(SCHEDULING_INTERVAL);

        // 4. Create broker
        final DatacenterBrokerSimple broker = new DatacenterBrokerSimple(simulation);

        // 5. Create VMs
        final Vm vm0 = createVm(0);
        final Vm vm1 = createVm(1);
        final Vm vm2 = createVm(2);

        // Attach migration listeners BEFORE starting simulation
        attachMigrationListeners(vm0);
        attachMigrationListeners(vm1);
        attachMigrationListeners(vm2);

        final List<Vm> vmList = List.of(vm0, vm1, vm2);
        broker.submitVmList(vmList);

        // 6. Create cloudlets (one per VM so all three are busy)
        final List<Cloudlet> cloudletList = new ArrayList<>();
        for (int i = 0; i < vmList.size(); i++) {
            cloudletList.add(createCloudlet(i, vmList.get(i)));
        }
        broker.submitCloudletList(cloudletList);

        // 7. Schedule a manual migration: move vm1 from host0 → host1 at t = 3 s
        //    This fires AFTER initial placement so host0 is already overloaded.
        final boolean[] migrationDone = {false};
        simulation.addOnClockTickListener(info -> {
            if (!migrationDone[0] && info.getTime() >= 3.0) {
                migrationDone[0] = true;
                triggerMigration(simulation, vm1, host1, datacenter);
            }
        });

        // 8. Run
        simulation.start();

        // 9. Print cloudlet results
        System.out.println("\n" + "─".repeat(65));
        System.out.println("  Cloudlet Execution Results");
        System.out.println("─".repeat(65));
        new CloudletsTableBuilder(broker.getCloudletFinishedList()).build();

        // 10. Print final VM→host placement
        printFinalPlacement(broker.getCloudletFinishedList());
    }

    // ── Factory helpers ──────────────────────────────────────────────────────

    private Host createHost(long pes, long ramMb, long bwMbps, long storMb) {
        final List<Pe> peList = new ArrayList<>();
        for (int i = 0; i < pes; i++) {
            peList.add(new PeSimple(1_000));   // 1000 MIPS per PE
        }
        return new HostSimple(ramMb, bwMbps, storMb, peList);
    }

    private Vm createVm(int id) {
        return new VmSimple(id, VM_MIPS, VM_PES)
                .setRam(VM_RAM_MB)
                .setBw(VM_BW)
                .setSize(VM_STOR);
    }

    private Cloudlet createCloudlet(int id, Vm vm) {
        final Cloudlet cloudlet = new CloudletSimple(id, CLOUDLET_LENGTH, CLOUDLET_PES);
        cloudlet.setUtilizationModelCpu(new UtilizationModelFull());
        cloudlet.setUtilizationModelRam(new UtilizationModelDynamic(0.1));
        cloudlet.setUtilizationModelBw(new UtilizationModelDynamic(0.1));
        cloudlet.setVm(vm);
        return cloudlet;
    }

    // ── Migration ────────────────────────────────────────────────────────────

    /**
     * Manually trigger a live migration of {@code vm} to {@code targetHost}.
     * CloudSim Plus models the migration as a data transfer whose duration
     * depends on VM RAM size and available bandwidth, producing realistic
     * "migration started / finished" log output.
     */
    private void triggerMigration(CloudSimPlus simulation, Vm vm, Host targetHost, Datacenter datacenter) {
        final Host sourceHost = vm.getHost();

        if (!vm.isCreated()) {
            System.out.printf(
                    "[t=%.1f] ⚠  VM %d has not been placed yet – migration skipped.%n",
                    simulation.clock(), vm.getId());
            return;
        }

        if (sourceHost.equals(targetHost)) {
            System.out.printf(
                    "[t=%.1f] ⚠  VM %d is already on Host %d – no migration needed.%n",
                    simulation.clock(), vm.getId(), targetHost.getId());
            return;
        }

        System.out.printf(
                "%n[t=%.1f] ★  Requesting migration of VM %d  |  Host %d → Host %d%n",
                simulation.clock(), vm.getId(), sourceHost.getId(), targetHost.getId());

        /*
         * addMigratingInVm() is the internal CloudSim Plus API call that
         * starts the data-transfer phase of a live migration.
         * The framework will log "VM migration from Host X to Host Y finished"
         * once the transfer completes.
         */
        datacenter.requestVmMigration(vm, targetHost);
    }

    // ── Listeners ────────────────────────────────────────────────────────────

    private void attachMigrationListeners(Vm vm) {
        vm.addOnMigrationStartListener(this::onMigrationStart);
        vm.addOnMigrationFinishListener(this::onMigrationFinish);
    }

    private void onMigrationStart(VmHostEventInfo info) {
        System.out.printf(
                "[t=%6.1f]  Migration STARTED  – VM %-2d  source Host %d → target Host %d%n",
                info.getTime(),
                info.getVm().getId(),
                info.getVm().getHost().getId(),     // still the old host at start
                info.getHost().getId());
    }

    private void onMigrationFinish(VmHostEventInfo info) {
        System.out.printf(
                "[t=%6.1f]  Migration FINISHED – VM %-2d  now running on Host %d%n",
                info.getTime(),
                info.getVm().getId(),
                info.getHost().getId());
    }

    // ── Post-simulation report ───────────────────────────────────────────────

    private void printFinalPlacement(List<Cloudlet> finished) {
        System.out.println("\n" + "─".repeat(65));
        System.out.printf("  %-10s  %-8s  %-20s%n", "Cloudlet", "VM", "Last Host");
        System.out.println("─".repeat(65));
        finished.stream()
                .sorted((a, b) -> (int)(a.getId() - b.getId()))
                .forEach(cl -> {
                    final Vm   vm   = cl.getVm();
                    final Host last = vm.getHost();
                    final String hostStr = (last != null && last != Host.NULL)
                            ? "Host " + last.getId()
                            : "unknown";
                    System.out.printf("  %-10d  VM %-5d  %-20s%n",
                            cl.getId(), vm.getId(), hostStr);
                });
        System.out.println("─".repeat(65));
    }

    private static final class PinningVmAllocationPolicy extends VmAllocationPolicySimple {

        private final Host host0;
        private final Host host1;

        PinningVmAllocationPolicy(Host host0, Host host1) {
            this.host0 = host0;
            this.host1 = host1;
        }

        @Override
        public Optional<Host> defaultFindHostForVm(final Vm vm) {
            return switch ((int) vm.getId()) {
                case 0, 1 -> host0.isSuitableForVm(vm) ? Optional.of(host0) : Optional.empty();
                case 2    -> host1.isSuitableForVm(vm) ? Optional.of(host1) : Optional.empty();
                default   -> super.defaultFindHostForVm(vm);
            };
        }
    }
}