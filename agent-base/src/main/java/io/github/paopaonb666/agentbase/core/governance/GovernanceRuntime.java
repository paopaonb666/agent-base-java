package io.github.paopaonb666.agentbase.core.governance;

import io.github.paopaonb666.agentbase.core.approval.ApprovalService;
import io.github.paopaonb666.agentbase.core.audit.AuditService;
import io.github.paopaonb666.agentbase.core.budget.BudgetPolicy;
import io.github.paopaonb666.agentbase.core.budget.BudgetService;
import io.github.paopaonb666.agentbase.core.budget.CostCalculator;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.policy.ToolPolicyEngine;
import io.github.paopaonb666.agentbase.core.sandbox.DockerSandbox;
import io.github.paopaonb666.agentbase.core.sandbox.NoopSandbox;
import io.github.paopaonb666.agentbase.core.sandbox.ProcessSandbox;
import io.github.paopaonb666.agentbase.core.sandbox.SandboxProvider;
import io.github.paopaonb666.agentbase.core.security.AuthorizationService;
import io.github.paopaonb666.agentbase.core.security.ContentTrustPolicy;
import io.github.paopaonb666.agentbase.core.security.PiiRedactor;

import java.time.Duration;

/** 治理服务组合根：由 AgentRuntime.create 按 Settings 装配；静态 holder 供工具/模型/路由读取。 */
public final class GovernanceRuntime {

    private static volatile GovernanceRuntime current = new GovernanceRuntime(new Settings());

    private final AuthorizationService authorization;
    private final ToolPolicyEngine policy;
    private final ApprovalService approvals;
    private final SandboxProvider sandbox;
    private final AuditService audit;
    private final BudgetService budget;
    private final ContentTrustPolicy trust;
    private final PiiRedactor pii;
    private final ToolAbuseGuard abuseGuard;
    private final Settings settings;

    public GovernanceRuntime(Settings settings) {
        this(settings, null);
    }

    public GovernanceRuntime(Settings settings, javax.sql.DataSource dataSource) {
        this.settings = settings == null ? new Settings() : settings;
        var g = this.settings.governance;
        this.authorization = AuthorizationService.fromJson(g.rolePermissionsJson);
        this.policy = ToolPolicyEngine.fromJson(g.toolPolicyMode, g.toolPolicyRulesJson);
        var approvalStore = dataSource == null ? null
                : new io.github.paopaonb666.agentbase.core.approval.JdbcApprovalStore(dataSource);
        var auditStore = dataSource == null ? null
                : new io.github.paopaonb666.agentbase.core.audit.JdbcAuditStore(dataSource);
        var budgetStore = dataSource == null ? null
                : new io.github.paopaonb666.agentbase.core.budget.JdbcBudgetStore(dataSource);
        this.approvals = new ApprovalService(approvalStore,
                Duration.ofSeconds(Math.max(1, g.approvalTtlSeconds)));
        this.sandbox = sandbox(g.sandboxProvider, g.sandboxDockerImage);
        this.pii = PiiRedactor.fromMode(g.piiRedactionMode);
        this.audit = new AuditService(auditStore, this.pii);
        this.budget = new BudgetService(BudgetPolicy.valueOf(
                (g.budgetEnforcement == null ? "enforce" : g.budgetEnforcement).toUpperCase()),
                budgetStore, CostCalculator.fromJson(g.llmPricingJson),
                Math.round(Math.max(0, g.budgetDefaultLimitUsd) * 1_000_000));
        this.trust = ContentTrustPolicy.fromMode(g.toolTrustMode);
        this.abuseGuard = new ToolAbuseGuard(g.toolMaxCallsPerRun, g.toolMaxCallsPerMinute,
                g.toolMaxResultBytes);
    }

    private static SandboxProvider sandbox(String provider, String dockerImage) {
        String p = provider == null ? "noop" : provider.trim().toLowerCase();
        return switch (p) {
            case "process" -> new ProcessSandbox();
            case "docker" -> new DockerSandbox(dockerImage);
            default -> new NoopSandbox();
        };
    }

    public static GovernanceRuntime current() {
        return current;
    }

    public static void configure(Settings settings) {
        current = new GovernanceRuntime(settings);
    }

    public static void configure(Settings settings, javax.sql.DataSource dataSource) {
        current = new GovernanceRuntime(settings, dataSource);
    }

    public static void resetForTests() {
        current = new GovernanceRuntime(new Settings());
    }

    public Settings settings() { return settings; }
    public AuthorizationService authorization() { return authorization; }
    public ToolPolicyEngine policy() { return policy; }
    public ApprovalService approvals() { return approvals; }
    public SandboxProvider sandbox() { return sandbox; }
    public AuditService audit() { return audit; }
    public BudgetService budget() { return budget; }
    public ContentTrustPolicy trust() { return trust; }
    public PiiRedactor pii() { return pii; }
    public ToolAbuseGuard abuseGuard() { return abuseGuard; }
}
