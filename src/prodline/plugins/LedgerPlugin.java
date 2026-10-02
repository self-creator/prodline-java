package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.workflow.Ledger;

/** 台账服务：把 Ledger 作为共享服务提供出去（产出方/核验方共用同一个实例——单一真相源）。 */
public final class LedgerPlugin implements Capability {

    private final Ledger ledger;

    public LedgerPlugin(Ledger ledger) { this.ledger = ledger; }

    @Override public String name() { return "ledger"; }

    @Override public void apply(CapabilityContext ctx) {
        ctx.provide(ledger);
    }

    /** 供依赖方按类型取（ctx.get(Ledger.class)）。 */
    public static Ledger get(CapabilityContext ctx) {
        return ctx.get(Ledger.class);
    }
}
