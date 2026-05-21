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
import org.cloudsimplus.utilizationmodels.UtilizationModel;
import org.cloudsimplus.utilizationmodels.UtilizationModelDynamic;
import org.cloudsimplus.vms.Vm;
import org.cloudsimplus.vms.VmSimple;
import org.cloudsimplus.allocationpolicies.migration.VmAllocationPolicyMigrationBestFitStaticThreshold;
import org.cloudsimplus.selectionpolicies.VmSelectionPolicyMinimumUtilization;
import org.cloudsimplus.listeners.VmHostEventInfo;
import org.cloudsimplus.utilizationmodels.UtilizationModelAbstract;

import java.util.ArrayList;
import java.util.List;

/**
 * Experiment 6 — Proper Overload-Triggered VM Migration
 *
 * Goal     : Simulate REAL overload detection. When Host 0 CPU exceeds the
 *            over-utilisation threshold (75%), the allocation policy
 *            automatically selects a VM and migrates it to Host 1.
 *
 * Key design decisions
 * --------------------
 *  1. VmAllocationPolicyMigrationBestFitStaticThreshold
 *       - Monitors every host every schedulingInterval seconds.
 *       - Triggers migration when a host's CPU util > UPPER_THRESHOLD (75%).
 *       - Selects victim VM via VmSelectionPolicyMinimumUtilization
 *         (migrates the VM using the least CPU so the remaining VMs benefit).
 *
 *  2. SpikyUtilizationModel  (inner class)
 *       - Phase 1 (0 – SPIKE_START s) : low  utilisation (10–20%)
 *       - Phase 2 (SPIKE_START onwards): high utilisation (85–95%)
 *       This guarantees Host 0 starts within limits and becomes overloaded
 *       mid-simulation, so we see a real overload event.
 *
 *  3. Host sizing
 *       - Host 0: deliberately tight (2 PEs) so two high-CPU VMs overflow it.
 *       - Host 1: spare capacity (4 PEs) to receive the migrated VM.
 *
 * Expected observations
 * ---------------------
 *   t ~= 0–SPIKE_START  : All VMs running quietly on their initial hosts.
 *   t ~= SPIKE_START     : CPU of VM 0 & VM 1 spikes; Host 0 becomes overloaded.
 *   t ~= SPIKE_START + Δ : Policy detects overload → migration fires automatically.
 *   Console prints       : "Migration STARTED" and "Migration FINISHED" events.
 *   Final table          : VM 1 shows Host 1 as its last host.
 */
public class Exp6V2 {

    // ── Scheduling ───────────────────────────────────────────────────────────
    /** How often (seconds) the datacenter re-evaluates host utilisation. */
    private static final int    SCHEDULING_INTERVAL = 2;

    // ── Overload thresholds ──────────────────────────────────────────────────
    /** Migrate OUT of a host when its CPU util exceeds this fraction. */
    private static final double UPPER_THRESHOLD     = 0.80;   // 75 %
    /** Migrate INTO a host only if its CPU util stays below this fraction. */
    private static final double LOWER_THRESHOLD     = 0.45;   // 30 %

    // ── CPU spike timing ─────────────────────────────────────────────────────
    /** Simulation second at which CPU usage jumps from low → high. */
    private static final double SPIKE_START         = 10.0;   // seconds

    // ── Host 0 (tight) ───────────────────────────────────────────────────────
    private static final long   HOST0_PES     = 2;
    private static final long   HOST0_RAM_MB  = 4_096;
    private static final long   HOST0_BW_MBPS = 10_000;
    private static final long   HOST0_STOR_MB = 100_000;

    // ── Host 1 (spacious) ────────────────────────────────────────────────────
    private static final long   HOST1_PES     = 4;
    private static final long   HOST1_RAM_MB  = 8_192;
    private static final long   HOST1_BW_MBPS = 10_000;
    private static final long   HOST1_STOR_MB = 100_000;

    // ── VM specs ─────────────────────────────────────────────────────────────
    private static final long   VM_PES    = 1;
    private static final long   VM_RAM_MB = 512;
    private static final long   VM_BW     = 1_000;
    private static final long   VM_STOR   = 10_000;
    private static final long   VM_MIPS   = 1_000;   // MIPS per PE

    // ── Cloudlet specs ───────────────────────────────────────────────────────
    private static final long   CLOUDLET_LENGTH = 50_000;   // MI — long enough to span the spike
    private static final long   CLOUDLET_PES    = 1;

    // ── Entry point ──────────────────────────────────────────────────────────
    public static void main(String[] args) {
        new Exp6V2().run();
    }

    private void run() {
        printBanner();

        // 1. Bootstrap
        final CloudSimPlus simulation = new CloudSimPlus();

        // 2. Hosts
        final Host host0 = createHost(HOST0_PES, HOST0_RAM_MB, HOST0_BW_MBPS, HOST0_STOR_MB);
        final Host host1 = createHost(HOST1_PES, HOST1_RAM_MB, HOST1_BW_MBPS, HOST1_STOR_MB);

        // 3. Migration-aware allocation policy
        //    BestFit + static threshold:  moves VMs when host CPU > UPPER_THRESHOLD
        //    VmSelectionPolicyMinimumUtilization: picks the VM with lowest CPU to migrate out
        final var allocationPolicy =
                new VmAllocationPolicyMigrationBestFitStaticThreshold(
                        new VmSelectionPolicyMinimumUtilization(),
                        UPPER_THRESHOLD
                );
        allocationPolicy.setUnderUtilizationThreshold(LOWER_THRESHOLD);
        // 4. Datacenter
        final Datacenter datacenter =
                new DatacenterSimple(simulation, List.of(host0, host1), allocationPolicy);
        datacenter.setSchedulingInterval(SCHEDULING_INTERVAL);

        // 5. Broker
        final DatacenterBrokerSimple broker = new DatacenterBrokerSimple(simulation);

        // 6. VMs  — VM 0 & VM 1 go to Host 0 (will overload it after spike)
        //           VM 2 goes to Host 1 (acts as anchor / light load)
        final Vm vm0 = createVm(0);
        final Vm vm1 = createVm(1);
        final Vm vm2 = createVm(2);

        attachMigrationListeners(vm0);
        attachMigrationListeners(vm1);
        attachMigrationListeners(vm2);

        broker.submitVmList(List.of(vm0, vm1, vm2));

        // 7. Cloudlets with spiky CPU model
        //    vm0 & vm1 spike hard → Host 0 overloads → policy migrates one of them
        //    vm2 stays low so Host 1 remains a viable target
        final List<Cloudlet> cloudlets = List.of(
                createCloudlet(0, vm0, new SpikyUtilizationModel(0.15, 0.88, SPIKE_START)),
                createCloudlet(1, vm1, new SpikyUtilizationModel(0.12, 0.85, SPIKE_START)),
                createCloudlet(2, vm2, new SpikyUtilizationModel(0.10, 0.40, 999))  // vm2 stays quiet
        );
        broker.submitCloudletList(cloudlets);

        // 8. Print a live CPU snapshot every SCHEDULING_INTERVAL seconds
        simulation.addOnClockTickListener(info -> {
            double t = info.getTime();
            if (t > 0 && Math.abs(t % SCHEDULING_INTERVAL) < 0.1) {
                printCpuSnapshot(t, host0, host1);
            }
        });

        // 9. Run
        simulation.start();

        // 10. Results
        printResultsBanner();
        new CloudletsTableBuilder(broker.getCloudletFinishedList()).build();
        printFinalPlacement(broker.getCloudletFinishedList());
    }

    // ── Factory helpers ──────────────────────────────────────────────────────

    private Host createHost(long pes, long ramMb, long bwMbps, long storMb) {
        final List<Pe> peList = new ArrayList<>();
        for (int i = 0; i < pes; i++) {
            peList.add(new PeSimple(VM_MIPS));   // each PE = 1000 MIPS
        }
        return new HostSimple(ramMb, bwMbps, storMb, peList)
                .setStateHistoryEnabled(true);   // needed for utilisation tracking
    }

    private Vm createVm(int id) {
        return new VmSimple(id, VM_MIPS, VM_PES)
                .setRam(VM_RAM_MB)
                .setBw(VM_BW)
                .setSize(VM_STOR);
    }

    private Cloudlet createCloudlet(int id, Vm vm, UtilizationModel cpuModel) {
        final Cloudlet cl = new CloudletSimple(id, CLOUDLET_LENGTH, CLOUDLET_PES);
        cl.setUtilizationModelCpu(cpuModel);
        // RAM & BW stay low so only CPU triggers the overload
        cl.setUtilizationModelRam(new UtilizationModelDynamic(0.05));
        cl.setUtilizationModelBw(new UtilizationModelDynamic(0.05));
        cl.setVm(vm);
        return cl;
    }

    // ── Listeners ────────────────────────────────────────────────────────────

    private void attachMigrationListeners(Vm vm) {
        vm.addOnMigrationStartListener(this::onMigrationStart);
        vm.addOnMigrationFinishListener(this::onMigrationFinish);
    }

    private void onMigrationStart(VmHostEventInfo info) {
        System.out.printf(
                "%n [t=%6.2f] MIGRATION STARTED %n" +
                        "VM %-2d  :  Host %d  →  Host %d%n",
                info.getTime(),
                info.getVm().getId(),
                info.getVm().getHost().getId(),
                info.getHost().getId());
    }

    private void onMigrationFinish(VmHostEventInfo info) {
        System.out.printf(
                "%n [t=%6.2f]  MIGRATION FINISHED %n" +
                        " VM %-2d  :  now on Host %d%n" ,
                info.getTime(),
                info.getVm().getId(),
                info.getHost().getId());
    }

    // ── Live snapshot ────────────────────────────────────────────────────────

    private void printCpuSnapshot(double time, Host host0, Host host1) {
        System.out.printf(
                "[t=%5.1f]  CPU util ──  Host 0: %5.1f%%  |  Host 1: %5.1f%%%n",
                time,
                host0.getCpuPercentUtilization() * 100,
                host1.getCpuPercentUtilization() * 100);
    }

    // ── Post-simulation report ───────────────────────────────────────────────

    private void printFinalPlacement(List<Cloudlet> finished) {
        System.out.println("\n" + "─".repeat(65));
        System.out.printf("  %-12s  %-8s  %-20s%n", "Cloudlet", "VM", "Last Host");
        System.out.println("─".repeat(65));
        finished.stream()
                .sorted((a, b) -> (int) (a.getId() - b.getId()))
                .forEach(cl -> {
                    final Vm   vm   = cl.getVm();
                    final Host last = vm.getHost();
                    final String hostStr = (last != null && last != Host.NULL)
                            ? "Host " + last.getId()
                            : "unknown";
                    System.out.printf("  %-12d  VM %-5d  %-20s%n",
                            cl.getId(), vm.getId(), hostStr);
                });
        System.out.println("─".repeat(65));
    }

    // ── Banners ──────────────────────────────────────────────────────────────

    private void printBanner() {
        System.out.println("=".repeat(65));
        System.out.println("   Experiment 6 — Overload-Triggered VM Migration");
        System.out.println("   Upper threshold : " + (UPPER_THRESHOLD * 100) + "%");
        System.out.println("   CPU spike at    : t = " + SPIKE_START + " s");
        System.out.println("=".repeat(65));
    }

    private void printResultsBanner() {
        System.out.println("\n" + "─".repeat(65));
        System.out.println("  Cloudlet Execution Results");
        System.out.println("─".repeat(65));
    }

    // ════════════════════════════════════════════════════════════════════════
    //  SpikyUtilizationModel
    //  ─────────────────────
    //  Two-phase CPU model:
    //    Phase 1  [0, spikeStart)   → lowUtil   (e.g. 15%)   quiet period
    //    Phase 2  [spikeStart, ∞)   → highUtil  (e.g. 88%)   spike period
    //
    //  A small ±2% jitter is added via Math.sin so the graph looks natural
    //  rather than a hard step function.
    // ════════════════════════════════════════════════════════════════════════
    private static final class SpikyUtilizationModel extends UtilizationModelAbstract {

        private final double lowUtil;
        private final double highUtil;
        private final double spikeStart;

        SpikyUtilizationModel(double lowUtil, double highUtil, double spikeStart) {
            this.lowUtil    = lowUtil;
            this.highUtil   = highUtil;
            this.spikeStart = spikeStart;
        }

        @Override
        public double getUtilizationInternal(double time) {
            final double jitter = 0.02 * Math.sin(time * 0.8);

            if (time < spikeStart) {
                return clamp(lowUtil + jitter);
            } else {
                double rampFraction = Math.min((time - spikeStart) / 2.0, 1.0);
                double util = lowUtil + rampFraction * (highUtil - lowUtil);
                return clamp(util + jitter);
            }
        }

        private double clamp(double v) {
            return Math.max(0.0, Math.min(1.0, v));
        }
    }
}