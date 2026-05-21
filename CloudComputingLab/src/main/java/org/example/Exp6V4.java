package org.example;

import org.cloudsimplus.brokers.DatacenterBrokerSimple;
import org.cloudsimplus.builders.tables.CloudletsTableBuilder;
import org.cloudsimplus.cloudlets.Cloudlet;
import org.cloudsimplus.cloudlets.CloudletSimple;
import org.cloudsimplus.core.CloudSimPlus;
import org.cloudsimplus.datacenters.DatacenterSimple;
import org.cloudsimplus.hosts.Host;
import org.cloudsimplus.hosts.HostSimple;
import org.cloudsimplus.resources.Pe;
import org.cloudsimplus.resources.PeSimple;
import org.cloudsimplus.selectionpolicies.VmSelectionPolicy;
import org.cloudsimplus.utilizationmodels.UtilizationModelDynamic;
import org.cloudsimplus.vms.Vm;
import org.cloudsimplus.vms.VmSimple;
import org.cloudsimplus.allocationpolicies.migration.VmAllocationPolicyMigrationBestFitStaticThreshold;
import org.cloudsimplus.selectionpolicies.VmSelectionPolicyMinimumMigrationTime;
import org.cloudsimplus.listeners.VmHostEventInfo;
import org.cloudsimplus.utilizationmodels.UtilizationModelAbstract;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * Experiment 6 — GA-based VM Placement with Adaptive Threshold Migration
 *
 * Incorporates the following concepts from:
 * Alourani et al., "Energy efficient virtual machines placement in cloud
 * datacenters using genetic algorithm and adaptive thresholds",
 * PLoS ONE 19(1): e0296399, 2024.
 *
 * Features
 * --------
 *  1. Weighted multi-resource utilisation (Eq. 4)
 *       U = α·CPU + β·RAM + γ·Storage
 *
 *  2. Statistics-driven adaptive thresholds (Eqs. 5–15)
 *       Tl and Tu computed from cluster mean L̄ and std-dev σ each tick.
 *
 *  3. Midpoint m and near-idle host detection (Eq. 7, Algorithm 1)
 *       m = (Tl + Tu) / 2 — hosts between Tl and m are NEAR-IDLE
 *       and eligible to receive VMs from the migration list.
 *
 *  4. GA-based initial VM placement (Algorithm 2 + Eq. 18)
 *       Bi-objective fitness: minimise energy consumption + SLA violations.
 *
 *  5. SLA violation tracking (Eq. 17)
 *       overallSLAVs = (requestedMIPS − allocatedMIPS) / requestedMIPS
 *
 * Configuration
 * -------------
 *  Adjust NUM_HOSTS and NUM_VMS to test different scales.
 */
public class Exp6V4 {

    // ── Experiment scale ──────────────────────────────────────────────────────
    private static final int NUM_HOSTS = 5;
    private static final int NUM_VMS   = 30;

    // ── Scheduling ────────────────────────────────────────────────────────────
    private static final int    SCHEDULING_INTERVAL = 2;
    // ── VM allocation time limit ──────────────────────────────────────────────
    private static final double VM_ALLOCATION_TIMEOUT = 20.0; // seconds

    // ── CPU spike timing ──────────────────────────────────────────────────────
    private static final double SPIKE_START         = 10.0;

    // ── Host specs (applied to all hosts) ─────────────────────────────────────
    private static final long   HOST_PES     = 4;
    private static final long   HOST_RAM_MB  = 8_192;
    private static final long   HOST_BW_MBPS = 10_000;
    private static final long   HOST_STOR_MB = 100_000;

    // ── VM specs ──────────────────────────────────────────────────────────────
    private static final long   VM_PES    = 1;
    private static final long   VM_RAM_MB = 512;
    private static final long   VM_BW     = 1_000;
    private static final long   VM_STOR   = 10_000;
    private static final long   VM_MIPS   = 1_000;

    // ── Cloudlet specs ────────────────────────────────────────────────────────
    private static final long   CLOUDLET_LENGTH = 50_000;
    private static final long   CLOUDLET_PES    = 1;

    // ── Weighted utilisation factors (Eq. 4) ──────────────────────────────────
    private static final double ALPHA = 0.6;   // CPU weight
    private static final double BETA  = 0.3;   // RAM weight
    private static final double GAMMA = 0.1;   // Storage weight

    // ── Energy model constants, HP ProLiant ML110 G5 (Eq. 16) ────────────────
    private static final double E_IDLE = 93.7;    // watts at idle
    private static final double E_MAX  = 117.0;   // watts at peak

    // ── GA hyper-parameters (Algorithm 2) ────────────────────────────────────
    private static final int    GA_POPULATION   = 20;
    private static final int    GA_GENERATIONS  = 50;
    private static final double GA_CROSSOVER_P  = 0.8;
    private static final double GA_MUTATION_P   = 0.2;
    private static final int    GA_TOURNAMENT_K = 3;

    // ── Runtime state ─────────────────────────────────────────────────────────
    /** Algorithm 1 migration candidate list. */
    private final List<Vm> migrationList = new ArrayList<>();
    /** VMs that failed to be allocated within the time limit. */
    private final List<Vm> timedOutVms = new ArrayList<>();

    /** SLA tracking accumulators (Eq. 17). */
    private double totalRequestedMIPS = 0;
    private double totalAllocatedMIPS = 0;
    private int    migrationCount     = 0;

    /** Per-host accumulated energy in Joules (sampled each tick). */
    private double[] hostEnergyJoules;

    /** Simulation time of the last energy sample. */
    private double lastSampleTime = 0;

    // ── Entry point ───────────────────────────────────────────────────────────
    public static void main(String[] args) {
        new Exp6V4().run();
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  SIMULATION
    // ═════════════════════════════════════════════════════════════════════════

    private void run() {
        printBanner();

        final CloudSimPlus simulation = new CloudSimPlus();

        // Hosts and VMs
        final List<Host> hosts = createHostList(NUM_HOSTS);
        final List<Vm>   vms   = createVmList(NUM_VMS);
        hostEnergyJoules = new double[hosts.size()];

        // Allocation policy
        VmSelectionPolicy vmSelectionPolicy = new VmSelectionPolicyMinimumMigrationTime();
        final var allocationPolicy =
                new VmAllocationPolicyMigrationBestFitStaticThreshold(vmSelectionPolicy);

        // Datacenter
        final var datacenter = new DatacenterSimple(simulation, hosts, allocationPolicy);
        datacenter.setSchedulingInterval(SCHEDULING_INTERVAL);

        // Broker
        final var broker = new DatacenterBrokerSimple(simulation);

        // GA: optimised initial placement (Algorithm 2)
        System.out.println("\n[GA] Running Genetic Algorithm for initial VM placement...");
        int[] gaPlacement = runGeneticAlgorithm(vms, hosts);
        System.out.println("[GA] Recommended placement:");
        for (int i = 0; i < vms.size(); i++) {
            System.out.printf("     VM %d → Host %d%n", i, gaPlacement[i]);
        }

        // Apply GA placement
        for (int i = 0; i < gaPlacement.length; i++) {
            allocationPolicy.allocateHostForVm(vms.get(i), hosts.get(gaPlacement[i]));
        }

        broker.submitVmList(vms);
        broker.submitCloudletList(createCloudletList(vms));

        // Clock tick listener: sample energy, update thresholds, classify hosts
        simulation.addOnClockTickListener(info -> {
            double t = info.getTime();
            if (t > 0 && Math.abs(t % SCHEDULING_INTERVAL) < 0.1) {

                // Sample energy since last tick (Eq. 16)
                double delta = t - lastSampleTime;
                for (int i = 0; i < hosts.size(); i++) {
                    double u = weightedUtilisation(hosts.get(i));
                    hostEnergyJoules[i] += (E_IDLE + (E_MAX - E_IDLE) * u) * delta;
                }
                lastSampleTime = t;

                // Compute stats-driven thresholds (Eqs. 5–15)
                ClusterStats stats = computeClusterStats(hosts);
                double[] thresholds = computeAdaptiveThresholds(stats);
                double Tl = thresholds[0];
                double Tu = thresholds[1];

                // Push into CloudSim's policy
                allocationPolicy.setOverUtilizationThreshold(Tu);
                allocationPolicy.setUnderUtilizationThreshold(Tl);

                System.out.printf(
                        "[t=%5.1f] L̄=%.3f  σ=%.3f  Tl=%.3f  Tu=%.3f  m=%.3f%n",
                        t, stats.meanLoad, stats.stdDev, Tl, Tu, (Tl + Tu) / 2.0);

                printCpuSnapshot(t, hosts);
                detectHostStates(t, hosts, Tl, Tu);
                // Check for VMs that exceeded allocation timeout
                // Check for VMs that exceeded allocation timeout and cancel them
                if (t >= VM_ALLOCATION_TIMEOUT) {
                    List<Vm> waiting = new ArrayList<>(broker.getVmWaitingList());
                    for (Vm vm : waiting) {
                        if (!timedOutVms.contains(vm)) {
                            timedOutVms.add(vm);
                            System.out.printf(
                                    "[t=%5.1f] TIMEOUT: VM %d failed to allocate within %.1f s — SLA VIOLATION%n",
                                    t, vm.getId(), VM_ALLOCATION_TIMEOUT);
                        }
                    }
                    // Cancel all waiting VMs so the broker stops retrying
                    if (!waiting.isEmpty()) {
                        broker.getVmWaitingList().clear();
                        System.out.printf(
                                "[t=%5.1f] Cancelled %d unallocated VM(s) — broker will stop retrying.%n",
                                t, waiting.size());
                    }
                }
            }
        });

        simulation.start();

        // Results
        List<Cloudlet> finished = broker.getCloudletFinishedList();
        printResultsBanner();
        new CloudletsTableBuilder(finished).build();
        printFinalPlacement(finished);
        printSLAReport(finished, hosts);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  FACTORY METHODS
    // ═════════════════════════════════════════════════════════════════════════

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

    /**
     * Creates cloudlets with two utilisation profiles:
     *   - Spiky (first 2/3 of VMs): low CPU until SPIKE_START, then high.
     *   - Quiet (remaining 1/3): stays low throughout, acts as migration target.
     */
    private List<Cloudlet> createCloudletList(List<Vm> vms) {
        List<Cloudlet> cloudlets = new ArrayList<>();
        int spikyCount = Math.max(1, (int)(vms.size() * 0.67));

        for (int i = 0; i < vms.size(); i++) {
            double lowUtil  = 0.10 + (i % 3) * 0.02;
            double highUtil = 0.82 + (i % 3) * 0.03;
            SpikyUtilizationModel cpuModel = (i < spikyCount)
                    ? new SpikyUtilizationModel(lowUtil, highUtil, SPIKE_START)
                    : new SpikyUtilizationModel(0.10, 0.35, 999);
            cloudlets.add(createCloudlet(i, vms.get(i), cpuModel));
        }
        return cloudlets;
    }

    private Host createHost(long pes, long ramMb, long bwMbps, long storMb) {
        List<Pe> peList = new ArrayList<>();
        for (int i = 0; i < pes; i++) peList.add(new PeSimple(VM_MIPS));
        return new HostSimple(ramMb, bwMbps, storMb, peList).setStateHistoryEnabled(true);
    }

    private Vm createVm(int id) {
        return new VmSimple(id, VM_MIPS, VM_PES)
                .setRam(VM_RAM_MB).setBw(VM_BW).setSize(VM_STOR);
    }

    private Cloudlet createCloudlet(int id, Vm vm, SpikyUtilizationModel cpuModel) {
        final Cloudlet cl = new CloudletSimple(id, CLOUDLET_LENGTH, CLOUDLET_PES);
        cl.setUtilizationModelCpu(cpuModel);
        cl.setUtilizationModelRam(new UtilizationModelDynamic(0.05));
        cl.setUtilizationModelBw(new UtilizationModelDynamic(0.05));
        cl.setVm(vm);
        return cl;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  MIGRATION LISTENERS
    // ═════════════════════════════════════════════════════════════════════════

    private void attachMigrationListeners(Vm vm) {
        vm.addOnMigrationStartListener(this::onMigrationStart);
        vm.addOnMigrationFinishListener(this::onMigrationFinish);
    }

    private void onMigrationStart(VmHostEventInfo info) {
        migrationCount++;
        System.out.printf(
                "%n[t=%6.2f] MIGRATION STARTED  VM %-2d : Host %d → Host %d%n",
                info.getTime(), info.getVm().getId(),
                info.getVm().getHost().getId(), info.getHost().getId());
    }

    private void onMigrationFinish(VmHostEventInfo info) {
        System.out.printf(
                "%n[t=%6.2f] MIGRATION FINISHED VM %-2d : now on Host %d%n",
                info.getTime(), info.getVm().getId(), info.getHost().getId());
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  HOST STATE DETECTION  (Algorithm 1)
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Classifies each host into one of four zones and applies Algorithm 1 logic:
     *   OVERLOADED  (util > Tu)         : add lowest-CPU VM to migrationList
     *   UNDERLOADED (util < Tl)         : absorb from migrationList or consolidate
     *   NEAR-IDLE   (Tl ≤ util < m)     : paper's novelty — absorb from migrationList
     *   NORMAL      (m ≤ util ≤ Tu)     : no action
     */
    private void detectHostStates(double time, List<Host> hosts, double Tl, double Tu) {
        double m = (Tl + Tu) / 2.0;   // midpoint (Eq. 7)

        for (Host host : hosts) {
            double util = weightedUtilisation(host);

            if (util > Tu) {
                // Algorithm 1 lines 7–10: overloaded
                System.out.printf(
                        "[t=%5.1f] OVERLOADED  → Host %d (util=%.3f > Tu=%.3f)%n",
                        time, host.getId(), util, Tu);
                host.getVmList().stream()
                        .min(Comparator.comparingDouble(Vm::getCpuPercentUtilization))
                        .ifPresent(victim -> {
                            if (!migrationList.contains(victim)) {
                                migrationList.add(victim);
                                System.out.printf(
                                        "[t=%5.1f]   → VM %d added to migrationList%n",
                                        time, victim.getId());
                            }
                        });

            } else if (util < Tl) {
                // Algorithm 1 lines 11–26: underloaded
                System.out.printf(
                        "[t=%5.1f] UNDERLOADED → Host %d (util=%.3f < Tl=%.3f)%n",
                        time, host.getId(), util, Tl);
                handleMigrationCandidate(time, host, util, Tu, "UNDERLOADED");

            } else if (util < m) {
                // Algorithm 1 lines 27–40: near-idle (paper's key novelty)
                System.out.printf(
                        "[t=%5.1f] NEAR-IDLE  → Host %d (util=%.3f  Tl=%.3f < util < m=%.3f)%n",
                        time, host.getId(), util, Tl, m);
                handleMigrationCandidate(time, host, util, Tu, "NEAR-IDLE");

            } else {
                System.out.printf(
                        "[t=%5.1f] NORMAL     → Host %d (util=%.3f  m=%.3f < util < Tu=%.3f)%n",
                        time, host.getId(), util, m, Tu);
            }
        }
    }

    /**
     * Shared logic for UNDERLOADED and NEAR-IDLE hosts:
     * attempts to assign the first VM from the migrationList if it fits.
     */
    private void handleMigrationCandidate(
            double time, Host host, double util, double Tu, String zone) {
        if (migrationList.isEmpty()) {
            System.out.printf(
                    "[t=%5.1f]   → No VMs waiting. Host %d consolidation candidate.%n",
                    time, host.getId());
            return;
        }

        Vm candidate = migrationList.get(0);
        double vmRamFraction = (double) candidate.getRam().getAllocatedResource()
                / Math.max(1, host.getRam().getCapacity());
        double projectedUtil = util + vmRamFraction;

        if (projectedUtil < Tu) {
            migrationList.remove(candidate);
            System.out.printf(
                    "[t=%5.1f]   → [%s] VM %d assigned to Host %d "
                            + "(projected_util=%.3f < Tu=%.3f)%n",
                    time, zone, candidate.getId(), host.getId(), projectedUtil, Tu);
        } else {
            System.out.printf(
                    "[t=%5.1f]   → VM %d would overload Host %d. Skipped.%n",
                    time, candidate.getId(), host.getId());
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  WEIGHTED UTILISATION  (Eq. 4)
    // ═════════════════════════════════════════════════════════════════════════

    private double weightedUtilisation(Host h) {
        double cpu  = h.getCpuPercentUtilization();
        double ram  = (double) h.getRam().getAllocatedResource()
                / Math.max(1, h.getRam().getCapacity());
        double stor = (double) h.getStorage().getAllocatedResource()
                / Math.max(1, h.getStorage().getCapacity());
        return ALPHA * cpu + BETA * ram + GAMMA * stor;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  ADAPTIVE THRESHOLDS  (Eqs. 5–15)
    // ═════════════════════════════════════════════════════════════════════════

    private ClusterStats computeClusterStats(List<Host> hosts) {
        double[] loads = hosts.stream().mapToDouble(this::weightedUtilisation).toArray();
        double mean = Arrays.stream(loads).average().orElse(0);
        double variance = Arrays.stream(loads)
                .map(l -> (l - mean) * (l - mean))
                .average().orElse(0);
        return new ClusterStats(mean, Math.sqrt(variance));
    }

    private double[] computeAdaptiveThresholds(ClusterStats stats) {
        double L     = stats.meanLoad;
        double sigma = stats.stdDev;

        double optimal = (L <= 0.5) ? (1 - L) : 0.5;                          // Eq. 13
        double omega   = (sigma <= 0.5) ? (1 - sigma) : 0.4;                   // Eq. 14
        double mu      = omega / 2.0;                                            // Eq. 15
        double m1      = ((1 - optimal) <= L) ? mu * L * (1 - optimal) : 0.0;  // Eq. 11
        double m2      = (optimal >= L) ? omega * (optimal - L) : 0.0;          // Eq. 12
        double Us      = L + m1;                                                 // Eq. 9
        double Os      = L + m2;                                                 // Eq. 10

        double Tl = Math.max(0.10, Us - sigma);           // Eq. 5
        double Tu = Math.min(0.95, Os + sigma);           // Eq. 6
        if (Tl >= Tu) Tl = Math.max(0.10, Tu - 0.15);

        return new double[]{ Tl, Tu };
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  GENETIC ALGORITHM  (Algorithm 2 + Eq. 18)
    // ═════════════════════════════════════════════════════════════════════════

    private int[] runGeneticAlgorithm(List<Vm> vms, List<Host> hosts) {
        int numVMs   = vms.size();
        int numHosts = hosts.size();
        Random rng   = new Random(42);

        int[][] population = new int[GA_POPULATION][numVMs];
        for (int i = 0; i < GA_POPULATION; i++)
            for (int j = 0; j < numVMs; j++)
                population[i][j] = rng.nextInt(numHosts);

        int[]  best    = population[0].clone();
        double bestFit = Double.NEGATIVE_INFINITY;

        for (int gen = 0; gen < GA_GENERATIONS; gen++) {
            double[] fitness = evaluatePopulation(population, hosts);

            for (int i = 0; i < GA_POPULATION; i++) {
                if (fitness[i] > bestFit) {
                    bestFit = fitness[i];
                    best    = population[i].clone();
                }
            }

            if (gen % 10 == 0)
                System.out.printf("[GA] Generation %2d  bestFit=%.4f  placement=%s%n",
                        gen, bestFit, Arrays.toString(best));

            int[][] nextPop = new int[GA_POPULATION][numVMs];
            for (int i = 0; i < GA_POPULATION; i += 2) {
                int p1 = tournament(fitness, rng);
                int p2 = tournament(fitness, rng);

                int[] child1 = population[p1].clone();
                int[] child2 = population[p2].clone();
                if (rng.nextDouble() < GA_CROSSOVER_P) {
                    int point = 1 + rng.nextInt(numVMs - 1);
                    for (int k = point; k < numVMs; k++) {
                        int tmp = child1[k]; child1[k] = child2[k]; child2[k] = tmp;
                    }
                }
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

    /** Evaluates all chromosomes and returns fitness array (Eq. 18). */
    private double[] evaluatePopulation(int[][] pop, List<Host> hosts) {
        int n = pop.length;
        double[] ec   = new double[n];
        double[] slav = new double[n];
        for (int i = 0; i < n; i++) {
            ec[i]   = estimateEnergy(pop[i], hosts);
            slav[i] = estimateSLAV(pop[i], hosts);
        }

        double maxEc = Arrays.stream(ec).max().orElse(1);
        double minEc = Arrays.stream(ec).min().orElse(0);
        double maxSl = Arrays.stream(slav).max().orElse(1);
        double minSl = Arrays.stream(slav).min().orElse(0);

        double[] fitness = new double[n];
        for (int i = 0; i < n; i++) {
            double normEc = (maxEc - minEc) < 1e-9 ? 1.0 : (maxEc - ec[i]) / (maxEc - minEc);
            double normSl = (maxSl - minSl) < 1e-9 ? 1.0 : (maxSl - slav[i]) / (maxSl - minSl);
            fitness[i] = 0.5 * normEc + 0.5 * normSl;
        }
        return fitness;
    }

    /** Proxy energy estimate for a placement (Eq. 16). */
    private double estimateEnergy(int[] placement, List<Host> hosts) {
        int[] vmCount = new int[hosts.size()];
        for (int h : placement) vmCount[h]++;

        double total = 0;
        for (int h = 0; h < hosts.size(); h++) {
            if (vmCount[h] == 0) continue;
            double util = Math.min(1.0,
                    (vmCount[h] * VM_MIPS) / hosts.get(h).getTotalMipsCapacity());
            total += E_IDLE + (E_MAX - E_IDLE) * util;
        }
        return total;
    }

    /** Proxy SLA violation estimate for a placement (Eq. 17). */
    private double estimateSLAV(int[] placement, List<Host> hosts) {
        int[] vmCount = new int[hosts.size()];
        for (int h : placement) vmCount[h]++;

        double requested = 0, allocated = 0;
        for (int h = 0; h < hosts.size(); h++) {
            double req = vmCount[h] * VM_MIPS;
            requested += req;
            allocated += Math.min(req, hosts.get(h).getTotalMipsCapacity());
        }
        return requested == 0 ? 0 : (requested - allocated) / requested;
    }

    private int tournament(double[] fitness, Random rng) {
        int best = rng.nextInt(fitness.length);
        for (int k = 1; k < GA_TOURNAMENT_K; k++) {
            int cand = rng.nextInt(fitness.length);
            if (fitness[cand] > fitness[best]) best = cand;
        }
        return best;
    }

    private void mutate(int[] chromosome, int numHosts, Random rng) {
        for (int i = 0; i < chromosome.length; i++)
            if (rng.nextDouble() < GA_MUTATION_P)
                chromosome[i] = rng.nextInt(numHosts);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  REPORTING
    // ═════════════════════════════════════════════════════════════════════════

    private void printCpuSnapshot(double time, List<Host> hosts) {
        StringBuilder sb = new StringBuilder(String.format("[t=%5.1f]", time));
        for (Host h : hosts) {
            sb.append(String.format("  Host%d: %5.1f%% (w=%.3f)",
                    h.getId(), h.getCpuPercentUtilization() * 100, weightedUtilisation(h)));
        }
        System.out.println(sb);
    }

    private void printFinalPlacement(List<Cloudlet> finished) {
        System.out.println("\n" + "─".repeat(65));
        System.out.printf("  %-12s  %-8s  %-20s%n", "Cloudlet", "VM", "Last Host");
        System.out.println("─".repeat(65));
        finished.stream()
                .sorted(Comparator.comparingLong(Cloudlet::getId))
                .forEach(cl -> {
                    Host last = cl.getVm().getHost();
                    String hostStr = (last != null && last != Host.NULL)
                            ? "Host " + last.getId() : "unknown";
                    System.out.printf("  %-12d  VM %-5d  %-20s%n",
                            cl.getId(), cl.getVm().getId(), hostStr);
                });
        System.out.println("─".repeat(65));
    }

    /** Computes SLA violation ratio from finished cloudlets (Eq. 17). */
    private double computeSLAV(List<Cloudlet> finished) {
        for (Cloudlet cl : finished) {
            double requested    = cl.getLength();
            double actualTime   = cl.getFinishTime() - cl.getStartTime();
            double allocated    = actualTime * cl.getVm().getMips();
            totalRequestedMIPS += requested;
            totalAllocatedMIPS += Math.min(allocated, requested);
        }
        return totalRequestedMIPS == 0 ? 0
                : (totalRequestedMIPS - totalAllocatedMIPS) / totalRequestedMIPS;
    }

    private void printSLAReport(List<Cloudlet> finished, List<Host> hosts) {
        double slavRatio = computeSLAV(finished);

        System.out.println("\n" + "═".repeat(65));
        System.out.println("  SLA & ENERGY REPORT  (Paper: Eq. 16 + Eq. 17)");
        System.out.println("═".repeat(65));

        double totalKwh = 0;
        for (int i = 0; i < hosts.size(); i++) {
            double kwh = hostEnergyJoules[i] / 3_600_000.0;
            totalKwh  += kwh;
            System.out.printf("  Host %d : energy=%.4f kWh  (%.1f J)%n",
                    hosts.get(i).getId(), kwh, hostEnergyJoules[i]);
        }
        System.out.printf("  Total energy consumed : %.4f kWh%n%n", totalKwh);

        System.out.printf("  Total migrations          : %d%n", migrationCount);
        System.out.printf("  Total requested MIPS      : %.0f MI%n", totalRequestedMIPS);
        System.out.printf("  Total allocated MIPS      : %.0f MI%n", totalAllocatedMIPS);
        System.out.printf("  SLA violation ratio       : %.6f%n", slavRatio);
        System.out.printf("  SLA violation percentage  : %.4f%%%n%n", slavRatio * 100);

        if (slavRatio == 0.0)
            System.out.println("  No SLA violations detected.");
        else if (slavRatio < 0.01)
            System.out.println("  Minor SLA violations (< 1%) — within acceptable range.");
        else
            System.out.println("  Significant SLA violations detected.");

        // Timed-out (unallocated) VMs
        System.out.printf("  VMs failed to allocate (timeout > %.1f s) : %d%n",
                VM_ALLOCATION_TIMEOUT, timedOutVms.size());
        if (!timedOutVms.isEmpty()) {
            System.out.println("  Timed-out VM IDs:");
            for (Vm vm : timedOutVms) {
                System.out.printf("    → VM %d (requested %.0f MIPS, never allocated)%n",
                        vm.getId(), vm.getMips());
            }
            // Each timed-out VM requested CLOUDLET_LENGTH MI but got 0 — same unit as finished cloudlets
            double timeoutRequested = timedOutVms.size() * (double) CLOUDLET_LENGTH;
            totalRequestedMIPS += timeoutRequested;
// totalAllocatedMIPS unchanged — nothing was executed for these VMs

            double timeoutSlavRatio = timeoutRequested / totalRequestedMIPS;
            System.out.printf("  SLA violation from timeouts   : %.0f MI (%.4f%% of total requested)%n",
                    timeoutRequested, timeoutSlavRatio * 100);

            double updatedSlav = totalRequestedMIPS == 0 ? 0
                    : (totalRequestedMIPS - totalAllocatedMIPS) / totalRequestedMIPS;
            System.out.printf("  Updated SLA violation ratio   : %.6f (%.4f%%)%n%n",
                    updatedSlav, updatedSlav * 100);
        }

        System.out.println("═".repeat(65));

    }

    private void printBanner() {
        System.out.println("=".repeat(65));
        System.out.println("   Experiment 6 — GA-based VM Placement with Adaptive Thresholds");
        System.out.printf ("   Hosts: %d   VMs: %d   Spike at: t=%.1f s%n",
                NUM_HOSTS, NUM_VMS, SPIKE_START);
        System.out.println("=".repeat(65));
    }

    private void printResultsBanner() {
        System.out.println("\n" + "─".repeat(65));
        System.out.println("  Cloudlet Execution Results");
        System.out.println("─".repeat(65));
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  INNER CLASSES
    // ═════════════════════════════════════════════════════════════════════════

    /** Holds cluster-wide load statistics (Eq. 8). */
    private static final class ClusterStats {
        final double meanLoad;
        final double stdDev;
        ClusterStats(double mean, double std) {
            this.meanLoad = mean;
            this.stdDev   = std;
        }
    }

    /**
     * Two-phase CPU utilisation model (Eq. 4 input).
     *   Phase 1 [0, spikeStart) : lowUtil  — quiet period
     *   Phase 2 [spikeStart, ∞) : ramps to highUtil over 2 s, then holds
     * Small sinusoidal jitter (±2%) avoids an artificial step function.
     */
    private static final class SpikyUtilizationModel extends UtilizationModelAbstract {
        private final double lowUtil, highUtil, spikeStart;

        SpikyUtilizationModel(double lowUtil, double highUtil, double spikeStart) {
            this.lowUtil    = lowUtil;
            this.highUtil   = highUtil;
            this.spikeStart = spikeStart;
        }

        @Override
        public double getUtilizationInternal(double time) {
            double jitter = 0.02 * Math.sin(time * 0.8);
            if (time < spikeStart) return clamp(lowUtil + jitter);
            double ramp = Math.min((time - spikeStart) / 2.0, 1.0);
            return clamp(lowUtil + ramp * (highUtil - lowUtil) + jitter);
        }

        private double clamp(double v) { return Math.max(0.0, Math.min(1.0, v)); }
    }
}