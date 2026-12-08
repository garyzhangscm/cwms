package com.garyzhangscm.cwms.outbound.quantity;

import com.garyzhangscm.cwms.outbound.exception.OrderOperationException;
import com.garyzhangscm.cwms.outbound.model.Order;
import com.garyzhangscm.cwms.outbound.model.OrderLine;
import com.garyzhangscm.cwms.outbound.model.OrderStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import javax.persistence.EntityManager;
import java.util.*;
import java.util.function.Supplier;

@Component
public class ReservedOrderEdit {
    private final JdbcTemplate db;
    private final EntityManager em;
    private final ThreadLocal<Order> pending = new ThreadLocal<>();

    public ReservedOrderEdit(JdbcTemplate db, EntityManager em) { this.db=db; this.em=em; }

    Long existingOrder(Order edit) {
        String sql="SELECT o.outbound_order_id FROM outbound_order o WHERE ";
        List<Long> ids;
        if(edit.getId()!=null) ids=db.queryForList(sql+"o.outbound_order_id=?",Long.class,edit.getId());
        else ids=db.queryForList(sql+"o.warehouse_id=? AND o.number=? AND (? IS NULL OR o.client_id=?)",
                Long.class,edit.getWarehouseId(),edit.getNumber(),edit.getClientId(),edit.getClientId());
        require(ids.size()<=1,"Ambiguous order number. Refresh the order before editing.");
        return ids.isEmpty()?null:ids.get(0);
    }

    boolean validatingAfterSave(Order order) { return pending.get()==order; }
    private static void require(boolean condition,String message) {
        if(!condition) throw OrderOperationException.raiseException(message);
    }

    // Caller holds the same warehouse mutex and transaction as Allocate and manual Pick.
    Order save(long id,Order edit,Supplier<Order> writer,QuantityAllocationService allocations) {
        Map<String,Object> head=db.queryForMap("SELECT warehouse_id,client_id,status,cancel_requested,number FROM outbound_order WHERE outbound_order_id=? FOR UPDATE",id);
        require(Objects.equals(head.get("warehouse_id"),edit.getWarehouseId()) &&
                Objects.equals(head.get("client_id"),edit.getClientId()) && Objects.equals(head.get("number"),edit.getNumber()),
                "Quantity allocation order identity or owner changed. Refresh before saving.");
        edit.setId(id);
        List<Map<String,Object>> ledger=db.queryForList("SELECT q.*,ol.number AS line_number,ol.item_id AS current_item,ol.expected_quantity AS current_demand,ol.inventory_status_id AS current_stock_status FROM quantity_allocation_line q LEFT JOIN outbound_order_line ol ON ol.outbound_order_line_id=q.order_line_id AND ol.outbound_order_id=q.order_id WHERE q.order_id=? FOR UPDATE",id);
        int size=db.queryForObject("SELECT COUNT(*) FROM outbound_order_line WHERE outbound_order_id=?",Integer.class,id);
        require(size==ledger.size(),"Existing allocation lines do not match the order. Supervisor review required.");
        Map<Long,OrderLine> incoming=new HashMap<>();
        List<OrderLine> lines=edit.getOrderLines();
        require(lines!=null,"Order lines are required.");
        for(OrderLine line:lines) {
            line.setOrder(edit);
            if(line.getId()!=null) require(incoming.put(line.getId(),line)==null,"Duplicate order line. Refresh before saving.");
        }
        Map<Long,Long> retired=new LinkedHashMap<>();
        Set<Long> original=new HashSet<>();
        for(Map<String,Object> row:ledger) {
            long lineId=((Number)row.get("order_line_id")).longValue();
            original.add(lineId);
            require(Objects.equals(row.get("current_item"),row.get("item_id")) &&
                    Objects.equals(row.get("current_demand"),row.get("demand")) &&
                    Objects.equals(row.get("current_stock_status"),row.get("inventory_status_id")),
                    "Existing allocation line does not match its order line. Supervisor review required.");
            OrderLine line=incoming.get(lineId);
            if(line!=null && Objects.equals(row.get("item_id"),line.getItemId())) continue;
            long held=((Number)row.get("held")).longValue();
            require(held==0,"Release the "+held+" reserved units on order line "+row.get("line_number")+" before replacing or removing its item.");
            require(((Number)row.get("committed")).longValue()==0,"A picked order line cannot be replaced.");
            retired.put(lineId,((Number)row.get("revision")).longValue());
        }
        require(original.containsAll(incoming.keySet()),"An order line changed in another session. Refresh before saving.");
        require(lines.size()==size,"Quantity allocation order lines can only be replaced one for one.");
        if(retired.isEmpty()) {
            allocations.validateOrderSave(edit);
            return writer.get();
        }
        require("OPEN".equals(head.get("status")) && edit.getStatus()==OrderStatus.OPEN &&
                !Boolean.TRUE.equals(head.get("cancel_requested")) && !Boolean.TRUE.equals(edit.getCancelRequested()),
                "Only open orders may replace quantity allocation items.");
        require(Boolean.TRUE.equals(edit.getAllowForManualPick()),"Keep Manual Pick enabled for a quantity-allocated order.");
        Set<Long> items=new HashSet<>();
        for(OrderLine line:lines) {
            require(line.getItemId()!=null && items.add(line.getItemId()) && line.getExpectedQuantity()!=null &&
                    line.getExpectedQuantity()>0 && line.getInventoryStatusId()!=null && !Boolean.TRUE.equals(line.getNonAllocatable()),
                    "Use positive allocatable lines with one line per item.");
        }
        int shipmentLines=db.queryForObject("SELECT COUNT(*) FROM shipment_line sl JOIN outbound_order_line ol ON ol.outbound_order_line_id=sl.outbound_order_line_id WHERE ol.outbound_order_id=?",Integer.class,id);
        require(shipmentLines==0,"Order has shipment activity. Complete or resolve it before replacing an item.");
        pending.set(edit);
        try {
            Order saved=writer.get();
            em.flush();
            require(Objects.equals(saved.getId(),id),"Saved order identity changed.");
            for(long old:retired.keySet())
                require(db.update("DELETE FROM quantity_allocation_line WHERE order_id=? AND order_line_id=? AND held=0 AND committed=0 AND revision=?",id,old,retired.get(old))==1,
                        "Allocation changed. Refresh before saving.");
            int inserted=0;
            for(OrderLine line:saved.getOrderLines()) {
                Long key=Objects.requireNonNull(line.getId(),"Missing persisted line identity");
                if(original.contains(key) && !retired.containsKey(key)) continue;
                long revision=retired.containsKey(key)?Math.addExact(retired.get(key),1L):0L;
                inserted+=db.update("INSERT INTO quantity_allocation_line(order_line_id,order_id,warehouse_id,item_id,inventory_status_id,client_id,demand,held,committed,revision) SELECT ol.outbound_order_line_id,o.outbound_order_id,o.warehouse_id,ol.item_id,ol.inventory_status_id,COALESCE(o.client_id,0),ol.expected_quantity,0,0,? FROM outbound_order_line ol JOIN outbound_order o ON o.outbound_order_id=ol.outbound_order_id WHERE o.outbound_order_id=? AND ol.outbound_order_line_id=?",revision,id,key);
            }
            require(inserted==retired.size(),"Replacement lines were not persisted. Refresh before saving.");
            allocations.validateOrderSave(saved);
            return saved;
        } finally { pending.remove(); }
    }
}
