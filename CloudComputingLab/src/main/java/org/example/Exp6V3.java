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
import org.cloudsimplus.selectionpolicies.VmSelectionPolicy;
import org.cloudsimplus.utilizationmodels.UtilizationModel;
import org.cloudsimplus.utilizationmodels.UtilizationModelDynamic;
import org.cloudsimplus.vms.Vm;
import org.cloudsimplus.vms.VmSimple;
import org.cloudsimplus.allocationpolicies.migration.VmAllocationPolicyMigrationBestFitStaticThreshold;
import org.cloudsimplus.selectionpolicies.VmSelectionPolicyMinimumUtilization;
import org.cloudsimplus.selectionpolicies.VmSelectionPolicyMinimumMigrationTime;
import org.cloudsimplus.listeners.VmHostEventInfo;
import org.cloudsimplus.utilizationmodels.UtilizationModelAbstract;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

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
public class Exp6V3 {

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

    // ── VM specs ─────────────────────────────────────────────────────────────
    private static final long   VM_PES    = 1;
    private static final long   VM_RAM_MB = 512;
    private static final long   VM_BW     = 1_000;
    private static final long   VM_STOR   = 10_000;
    private static final long   VM_MIPS   = 1_000;   // MIPS per PE

    // ── Cloudlet specs ───────────────────────────────────────────────────────
    private static final long   CLOUDLET_LENGTH = 50_000;   // MI — long enough to span the spike
    private static final long   CLOUDLET_PES    = 1;

    private static final double ALPHA = 0.6;  // CPU weight
    private static final double BETA  = 0.3;  // RAM weight
    private static final double GAMMA = 0.1;  // Storage weight

    private final List<Vm> migrationList = new ArrayList<>();

    private double totalRequestedMIPS = 0;
    private double totalAllocatedMIPS = 0;
    private int    migrationCount     = 0;

    // ── GA hyper-parameters (Algorithm 2) ────────────────────────────────────
    private static final int    GA_POPULATION   = 20;
    private static final int    GA_GENERATIONS  = 50;
    private static final double GA_CROSSOVER_P  = 0.8;
    private static final double GA_MUTATION_P   = 0.2;
    private static final int    GA_TOURNAMENT_K = 3;

    // ── Energy model constants (Eq. 16, HP ProLiant ML110 G5) ────────────────
    private static final double E_IDLE = 93.7;   // watts at idle
    private static final double E_MAX  = 117.0;  // watts at peak

    // ── Experiment scale (change these to test different configurations) ──────
    private static final int NUM_HOSTS = 5;
    private static final int NUM_VMS   = 10;

    // ── Host specs (applied to ALL hosts) ────────────────────────────────────
    private static final long   HOST_PES     = 4;
    private static final long   HOST_RAM_MB  = 8_192;
    private static final long   HOST_BW_MBPS = 10_000;
    private static final long   HOST_STOR_MB = 100_000;

    // ── Entry point ──────────────────────────────────────────────────────────
    public static void main(String[] args) {
        new Exp6V3().run();
    }

    private void run() {
        printBanner();

        // 1. Bootstrap
        final CloudSimPlus simulation = new CloudSimPlus();

        final List<Host> hostList = createHostList(NUM_HOSTS);
        final List<Vm>   vmList   = createVmList(NUM_VMS);

        // 3. Migration-aware allocation policy
        //    BestFit + static threshold:  moves VMs when host CPU > UPPER_THRESHOLD
        //    VmSelectionPolicyMinimumUtilization: picks the VM with lowest CPU to migrate out

        VmSelectionPolicy vmSelectionPolicy = new VmSelectionPolicyMinimumMigrationTime();

        final var allocationPolicy = new VmAllocationPolicyMigrationBestFitStaticThreshold( vmSelectionPolicy );
        allocationPolicy.setUnderUtilizationThreshold(LOWER_THRESHOLD);
        // 4. Datacenter
        final Datacenter datacenter =
                new DatacenterSimple(simulation, hostList, allocationPolicy);
        datacenter.setSchedulingInterval(SCHEDULING_INTERVAL);

        // 5. Broker
        final DatacenterBrokerSimple broker = new DatacenterBrokerSimple(simulation);


        // ── GA: find optimised initial placement before simulation starts ─────
        System.out.println("\n[GA] Running Genetic Algorithm for initial VM placement...");

        int[] gaPlacement = runGeneticAlgorithm(vmList, hostList);

        System.out.println("[GA] Recommended placement:");
        for (int i = 0; i < vmList.size(); i++) {
            System.out.printf("     VM %d → Host %d%n", i, gaPlacement[i]);
        }

        for (int i = 0; i < gaPlacement.length; i++) {
            Vm vm = vmList.get(i);
            Host host = hostList.get(gaPlacement[i]);

            datacenter.getVmAllocationPolicy().allocateHostForVm(vm, host);
        }

        broker.submitVmList(vmList);

        // 7. Cloudlets with spiky CPU model
        //    vm0 & vm1 spike hard → Host 0 overloads → policy migrates one of them
        //    vm2 stays low so Host 1 remains a viable target
        final List<Cloudlet> cloudlets = createCloudletList(vmList);
        broker.submitCloudletList(cloudlets);

        // 8. Print a live CPU snapshot every SCHEDULING_INTERVAL seconds
        simulation.addOnClockTickListener(info -> {
            double t = info.getTime();
            if (t > 0 && Math.abs(t % SCHEDULING_INTERVAL) < 0.1) {

                // Compute stats-driven thresholds (Eqs. 5–15)
                ClusterStats stats = computeClusterStats(hostList);
                double[] thresholds = computeAdaptiveThresholds(stats);
                double Tl = thresholds[0];
                double Tu = thresholds[1];
                double m  = (Tl + Tu) / 2.0;   // Eq. 7

                // Push into CloudSim's policy
                allocationPolicy.setOverUtilizationThreshold(Tu);
                allocationPolicy.setUnderUtilizationThreshold(Tl);

                System.out.printf(
                        "[t=%5.1f] L̄=%.3f  σ=%.3f  Tl=%.3f  Tu=%.3f  m=%.3f%n",
                        t, stats.meanLoad, stats.stdDev, Tl, Tu, m);

                printCpuSnapshot(t, hostList);
                detectHostStates(t, hostList, Tl, Tu);
            }
        });

        // 9. Run
        simulation.start();

        // 10. Results
        printResultsBanner();
        List<Cloudlet> finished = broker.getCloudletFinishedList();
        new CloudletsTableBuilder(finished).build();
        printFinalPlacement(broker.getCloudletFinishedList());
        printSLAReport(finished, hostList);
    }

    // ── Factory helpers ──────────────────────────────────────────────────────

    private List<Host> createHostList(int count) {
        List<Host> hosts = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            hosts.add(createHost(HOST_PES, HOST_RAM_MB, HOST_BW_MBPS, HOST_STOR_MB));
        }
        return hosts;
    }

    private List<Vm> createVmList(int count) {
        List<Vm> vms = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Vm vm = createVm(i);
            attachMigrationListeners(vm);
            vms.add(vm);
        }
        return vms;
    }

    private List<Cloudlet> createCloudletList(List<Vm> vms) {
        List<Cloudlet> cloudlets = new ArrayList<>();
        int spikyCount = Math.max(1, (int)(vms.size() * 0.67)); // 2/3 of VMs spike

        for (int i = 0; i < vms.size(); i++) {
            UtilizationModel cpuModel;
            if (i < spikyCount) {
                // Spiky VMs — will overload their host after SPIKE_START
                double lowUtil  = 0.10 + (i % 3) * 0.02;   // slight variation per VM
                double highUtil = 0.82 + (i % 3) * 0.03;
                cpuModel = new SpikyUtilizationModel(lowUtil, highUtil, SPIKE_START);
            } else {
                // Quiet VMs — stay low, act as migration targets
                cpuModel = new SpikyUtilizationModel(0.10, 0.35, 999);
            }
            cloudlets.add(createCloudlet(i, vms.get(i), cpuModel));
        }
        return cloudlets;
    }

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
        migrationCount++;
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

    private void printCpuSnapshot(double time, List<Host> hostList) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("[t=%5.1f]", time));
        for (Host h : hostList) {
            sb.append(String.format("  Host%d: %5.1f%% (w=%.3f)",
                    h.getId(),
                    h.getCpuPercentUtilization() * 100,
                    weightedUtilisation(h)));
        }
        System.out.println(sb);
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

    // ── Eq. 17: SLA violation ratio ──────────────────────────────────────────
    private double computeSLAV(List<Cloudlet> finished) {
        for (Cloudlet cl : finished) {
            // What the cloudlet requested (MI)
            double requested = cl.getLength();

            // What it actually got: actual CPU time × VM MIPS = effective MI delivered
            double actualCpuTime = cl.getFinishTime() - cl.getStartTime();
            double allocated = actualCpuTime * cl.getVm().getMips();

            // allocated can't exceed requested (no overshoot)
            totalRequestedMIPS += requested;
            totalAllocatedMIPS += Math.min(allocated, requested);
        }

        if (totalRequestedMIPS == 0) return 0;
        return (totalRequestedMIPS - totalAllocatedMIPS) / totalRequestedMIPS;
    }

    private void printSLAReport(List<Cloudlet> finished, List<Host> hosts) {
        double slavRatio = computeSLAV(finished);

        System.out.println("\n" + "═".repeat(65));
        System.out.println("  SLA & ENERGY REPORT  (Paper: Eq. 16 + Eq. 17)");
        System.out.println("═".repeat(65));

        // ── Per-host energy estimate (Eq. 16) ─────────────────────────────
        // Ec = Eidle + (Emax − Eidle) × U
        // Using HP ProLiant ML110 G5 values (same as paper):
        //   Eidle = 93.7 W,  Emax = 117 W
        final double E_IDLE = 93.7;
        final double E_MAX  = 117.0;

        double totalEnergy = 0;
        for (Host h : hosts) {
            double u  = weightedUtilisation(h);
            double ec = E_IDLE + (E_MAX - E_IDLE) * u;
            totalEnergy += ec;
            System.out.printf(
                    "  Host %d : weighted_util=%.3f  estimated_power=%.2f W%n",
                    h.getId(), u, ec);
        }
        System.out.printf("  Total estimated power : %.2f W%n%n", totalEnergy);

        // ── SLA violation summary (Eq. 17) ────────────────────────────────
        System.out.printf("  Total migrations          : %d%n", migrationCount);
        System.out.printf("  Total requested MIPS      : %.0f MI%n", totalRequestedMIPS);
        System.out.printf("  Total allocated MIPS      : %.0f MI%n", totalAllocatedMIPS);
        System.out.printf("  SLA violation ratio       : %.6f%n", slavRatio);
        System.out.printf("  SLA violation percentage  : %.4f%%%n", slavRatio * 100);

        // ── Interpret the result ──────────────────────────────────────────
        System.out.println();
        if (slavRatio == 0.0) {
            System.out.println("  No SLA violations detected.");
        } else if (slavRatio < 0.01) {
            System.out.println("  Minor SLA violations (< 1%) — within acceptable range.");
        } else {
            System.out.println("  Significant SLA violations detected.");
        }
        System.out.println("═".repeat(65));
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

    private void detectHostStates(double time, List<Host> hosts, double Tl, double Tu) {
        double m = (Tl + Tu) / 2.0;   // Eq. 7

        for (Host host : hosts) {
            double util = weightedUtilisation(host);

            // ── Algorithm 1: lines 7–10 (overloaded) ─────────────────────────
            if (util > Tu) {
                System.out.printf(
                        "[t=%5.1f] OVERLOADED  → Host %d (util=%.3f > Tu=%.3f)%n",
                        time, host.getId(), util, Tu);

                // Select the VM with lowest utilisation for migration
                host.getVmList().stream()
                        .min(Comparator.comparingDouble(
                                vm -> vm.getCpuPercentUtilization()))
                        .ifPresent(victim -> {
                            if (!migrationList.contains(victim)) {
                                migrationList.add(victim);
                                System.out.printf(
                                        "[t=%5.1f]   → VM %d added to migrationList%n",
                                        time, victim.getId());
                            }
                        });
            }

            // ── Algorithm 1: lines 11–26 (underloaded) ───────────────────────
            else if (util < Tl) {
                System.out.printf(
                        "[t=%5.1f] UNDERLOADED → Host %d (util=%.3f < Tl=%.3f)%n",
                        time, host.getId(), util, Tl);

                if (!migrationList.isEmpty()) {
                    Vm candidate = migrationList.get(0);
                    double vmRamFraction = (double) candidate.getRam().getAllocatedResource()
                            / Math.max(1, host.getRam().getCapacity());
                    double projectedUtil = util + vmRamFraction;

                    if (projectedUtil < Tu) {
                        // Host can absorb the VM without overloading
                        migrationList.remove(candidate);
                        System.out.printf(
                                "[t=%5.1f]   → VM %d CAN be assigned here "
                                        + "(projected_util=%.3f < Tu=%.3f)%n",
                                time, candidate.getId(), projectedUtil, Tu);
                    } else {
                        // Host would overflow — add its VMs to migration list instead
                        System.out.printf(
                                "[t=%5.1f]   → VM %d would overload host. "
                                        + "Host going to sleep mode.%n",
                                time, candidate.getId());
                    }
                } else {
                    // No waiting VMs — consolidate host (sleep mode)
                    System.out.printf(
                            "[t=%5.1f]   → No VMs waiting. Host %d consolidation candidate.%n",
                            time, host.getId());
                }
            }

            // ── Algorithm 1: lines 27–40 (near-idle — paper's key novelty) ───
            else if (util < m) {
                System.out.printf(
                        "[t=%5.1f] NEAR-IDLE  → Host %d (util=%.3f  Tl=%.3f < util < m=%.3f)%n",
                        time, host.getId(), util, Tl, m);

                if (!migrationList.isEmpty()) {
                    Vm candidate = migrationList.get(0);
                    double vmRamFraction = (double) candidate.getRam().getAllocatedResource()
                            / Math.max(1, host.getRam().getCapacity());
                    double projectedUtil = util + vmRamFraction;

                    if (projectedUtil < Tu) {
                        // Safe to assign — this is the paper's novelty
                        migrationList.remove(candidate);
                        System.out.printf(
                                "[t=%5.1f]   → [PAPER NOVELTY] VM %d assigned to NEAR-IDLE "
                                        + "Host %d (projected_util=%.3f < Tu=%.3f)%n",
                                time, candidate.getId(), host.getId(), projectedUtil, Tu);
                    } else {
                        System.out.printf(
                                "[t=%5.1f]   → VM %d would overload NEAR-IDLE host. Skipped.%n",
                                time, candidate.getId());
                    }
                } else {
                    System.out.printf(
                            "[t=%5.1f]   → No VMs waiting for assignment.%n", time);
                }
            }

            // ── Normal ────────────────────────────────────────────────────────
            else {
                System.out.printf(
                        "[t=%5.1f] NORMAL     → Host %d (util=%.3f  m=%.3f < util < Tu=%.3f)%n",
                        time, host.getId(), util, m, Tu);
            }
        }
    }

    private double weightedUtilisation(Host h) {
        double cpu  = h.getCpuPercentUtilization();
        double ram  = (double) h.getRam().getAllocatedResource()
                / Math.max(1, h.getRam().getCapacity());
        double stor = (double) h.getStorage().getAllocatedResource()
                / Math.max(1, h.getStorage().getCapacity());
        return ALPHA * cpu + BETA * ram + GAMMA * stor;
    }

    // ── Cluster statistics (Eq. 8) ───────────────────────────────────────────
    private static final class ClusterStats {
        final double meanLoad;
        final double stdDev;
        ClusterStats(double mean, double std) {
            this.meanLoad = mean;
            this.stdDev = std;
        }
    }

    private ClusterStats computeClusterStats(List<Host> hosts) {
        double[] loads = hosts.stream()
                .mapToDouble(this::weightedUtilisation)
                .toArray();

        double mean = Arrays.stream(loads).average().orElse(0);
        double variance = Arrays.stream(loads)
                .map(l -> (l - mean) * (l - mean))
                .average().orElse(0);

        return new ClusterStats(mean, Math.sqrt(variance));
    }

    // ── Eqs. 5–15: full threshold chain ──────────────────────────────────────
    private double[] computeAdaptiveThresholds(ClusterStats stats) {
        double L     = stats.meanLoad;
        double sigma = stats.stdDev;

        // Eq. 13
        double optimal = (L <= 0.5) ? (1 - L) : 0.5;

        // Eq. 14
        double omega = (sigma <= 0.5) ? (1 - sigma) : 0.4;

        // Eq. 15
        double mu = omega / 2.0;

        // Eq. 11
        double m1 = ((1 - optimal) <= L) ? mu * L * (1 - optimal) : 0.0;

        // Eq. 12
        double m2 = (optimal >= L) ? omega * (optimal - L) : 0.0;

        // Eqs. 9–10
        double Us = L + m1;
        double Os = L + m2;

        // Eqs. 5–6  (clamped so Tl < Tu always holds)
        double Tl = Math.max(0.10, Us - sigma);
        double Tu = Math.min(0.95, Os + sigma);
        if (Tl >= Tu) Tl = Math.max(0.10, Tu - 0.15);

        return new double[]{ Tl, Tu };
    }

    // ════════════════════════════════════════════════════════════════════════
//  GENETIC ALGORITHM  (Algorithm 2 + Eq. 18)
// ════════════════════════════════════════════════════════════════════════

    /**
     * Entry point. Runs the GA and returns the best VM→Host mapping found.
     * int[] result: index = VM id, value = host index.
     */
    private int[] runGeneticAlgorithm(List<Vm> vms, List<Host> hosts) {
        int numVMs   = vms.size();
        int numHosts = hosts.size();
        Random rng   = new Random(42);   // fixed seed for reproducibility

        // ── Initial population: random assignments ─────────────────────────
        int[][] population = new int[GA_POPULATION][numVMs];
        for (int i = 0; i < GA_POPULATION; i++)
            for (int j = 0; j < numVMs; j++)
                population[i][j] = rng.nextInt(numHosts);

        // ── Track best solution found across all generations ───────────────
        int[]  best    = population[0].clone();
        double bestFit = Double.NEGATIVE_INFINITY;

        // ── GA main loop (Algorithm 2) ─────────────────────────────────────
        for (int gen = 0; gen < GA_GENERATIONS; gen++) {

            // Evaluate fitness of every chromosome
            double[] fitness = evaluatePopulation(population, vms, hosts);

            // Track best
            for (int i = 0; i < GA_POPULATION; i++) {
                if (fitness[i] > bestFit) {
                    bestFit = fitness[i];
                    best    = population[i].clone();
                }
            }

            // Print progress every 10 generations
            if (gen % 10 == 0)
                System.out.printf("[GA] Generation %2d  bestFit=%.4f  placement=%s%n",
                        gen, bestFit, Arrays.toString(best));

            // Build next generation
            int[][] nextPop = new int[GA_POPULATION][numVMs];
            for (int i = 0; i < GA_POPULATION; i += 2) {

                // Tournament selection
                int p1 = tournament(fitness, rng);
                int p2 = tournament(fitness, rng);

                // Single-point crossover
                int[] child1 = population[p1].clone();
                int[] child2 = population[p2].clone();
                if (rng.nextDouble() < GA_CROSSOVER_P) {
                    int point = 1 + rng.nextInt(numVMs - 1);
                    for (int k = point; k < numVMs; k++) {
                        int tmp = child1[k];
                        child1[k] = child2[k];
                        child2[k] = tmp;
                    }
                }

                // Mutation
                mutate(child1, numHosts, rng);
                mutate(child2, numHosts, rng);

                nextPop[i] = child1;
                if (i + 1 < GA_POPULATION) nextPop[i + 1] = child2;
            }
            population = nextPop;
        }

        System.out.printf("[GA] Best placement found: %s  fitness=%.4f%n",
                Arrays.toString(best), bestFit);
        return best;
    }

    /**
     * Evaluate all chromosomes. Returns fitness array (Eq. 18).
     * Higher = better (lower energy + fewer violations).
     */
    private double[] evaluatePopulation(int[][] pop, List<Vm> vms, List<Host> hosts) {
        int n = pop.length;
        double[] ec   = new double[n];
        double[] slav = new double[n];

        for (int i = 0; i < n; i++) {
            ec[i]   = estimateEnergy(pop[i], hosts);
            slav[i] = estimateSLAV(pop[i], hosts);
        }

        // Normalise both objectives to [0,1]
        double maxEc = Arrays.stream(ec).max().orElse(1);
        double minEc = Arrays.stream(ec).min().orElse(0);
        double maxSl = Arrays.stream(slav).max().orElse(1);
        double minSl = Arrays.stream(slav).min().orElse(0);

        double[] fitness = new double[n];
        for (int i = 0; i < n; i++) {
            // Eq. 18: w=0.5 for each objective
            double normEc = (maxEc - minEc) < 1e-9 ? 1.0
                    : (maxEc - ec[i]) / (maxEc - minEc);
            double normSl = (maxSl - minSl) < 1e-9 ? 1.0
                    : (maxSl - slav[i]) / (maxSl - minSl);
            fitness[i] = 0.5 * normEc + 0.5 * normSl;
        }
        return fitness;
    }

    /**
     * Proxy energy estimate for a placement (Eq. 16).
     * Ec = Eidle + (Emax − Eidle) × U
     * Sums across all active hosts.
     */
    private double estimateEnergy(int[] placement, List<Host> hosts) {
        int[] vmCount = new int[hosts.size()];
        for (int h : placement) vmCount[h]++;

        double total = 0;
        for (int h = 0; h < hosts.size(); h++) {
            if (vmCount[h] == 0) continue;
            double hostMIPS = hosts.get(h).getTotalMipsCapacity();
            double util     = Math.min(1.0, (vmCount[h] * VM_MIPS) / hostMIPS);
            total += E_IDLE + (E_MAX - E_IDLE) * util;
        }
        return total;
    }

    /**
     * Proxy SLA violation estimate (Eq. 17).
     * Hosts with more VMs than their MIPS can serve generate violations.
     */
    private double estimateSLAV(int[] placement, List<Host> hosts) {
        int[] vmCount = new int[hosts.size()];
        for (int h : placement) vmCount[h]++;

        double requested = 0, allocated = 0;
        for (int h = 0; h < hosts.size(); h++) {
            double hostMIPS = hosts.get(h).getTotalMipsCapacity();
            double req      = vmCount[h] * VM_MIPS;
            requested += req;
            allocated += Math.min(req, hostMIPS);
        }
        return requested == 0 ? 0 : (requested - allocated) / requested;
    }

    /** Tournament selection — returns index of winner in population. */
    private int tournament(double[] fitness, Random rng) {
        int best = rng.nextInt(fitness.length);
        for (int k = 1; k < GA_TOURNAMENT_K; k++) {
            int cand = rng.nextInt(fitness.length);
            if (fitness[cand] > fitness[best]) best = cand;
        }
        return best;
    }

    /** Swap mutation: each gene randomly reassigned with probability GA_MUTATION_P. */
    private void mutate(int[] chromosome, int numHosts, Random rng) {
        for (int i = 0; i < chromosome.length; i++)
            if (rng.nextDouble() < GA_MUTATION_P)
                chromosome[i] = rng.nextInt(numHosts);
    }
}