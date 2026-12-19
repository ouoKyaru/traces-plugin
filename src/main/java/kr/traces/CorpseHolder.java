package kr.traces;

import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

/** 시체 창임을 알아보는 표시 */
final class CorpseHolder implements InventoryHolder {
    final Corpse corpse;

    CorpseHolder(Corpse corpse) {
        this.corpse = corpse;
    }

    @Override
    public Inventory getInventory() {
        return corpse.inventory();
    }
}
