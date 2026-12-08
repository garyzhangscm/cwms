package com.garyzhangscm.cwms.outbound.quantity;
import com.garyzhangscm.cwms.outbound.model.*;
import com.garyzhangscm.cwms.outbound.service.*;
import com.garyzhangscm.cwms.outbound.controller.OrderController;
import com.garyzhangscm.cwms.outbound.clients.RestTemplateProxy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import javax.persistence.*;
import java.util.*;
import static org.mockito.Mockito.*;

public class ReservedOrderEditTest {
    static Order current;
    static void inject(Object o,String name,Object val)throws Exception{
        var f=o.getClass().getDeclaredField(name);f.setAccessible(true);f.set(o,val);
    }
    static Order order(Long id,Long lineId,long sku,long count){
        Order o=new Order();o.setId(id);o.setWarehouseId(1L);o.setNumber("TEST-REPLACEMENT");o.setAllowForManualPick(true);o.setStatus(OrderStatus.OPEN);
        OrderLine l=new OrderLine();l.setOrder(o);l.setId(lineId);l.setNumber("1");l.setItemId(sku);l.setExpectedQuantity(count);l.setInventoryStatusId(1L);l.setItem(new Item());o.setOrderLines(new ArrayList<>(List.of(l)));return o;
    }
    static void reserve(QuantityAllocationService service,long line,long qty,long rev){
        var r=new QuantityAllocationService.Request();r.requestId=UUID.randomUUID().toString();var u=new QuantityAllocationService.Update();u.orderLineId=line;u.held=qty;u.revision=rev;r.lines=List.of(u);service.update(1,215,null,r);
    }
    static void check(boolean condition){if(!condition)throw new AssertionError();}
    @org.junit.jupiter.api.Test
    void replacingReservedItemRequiresRelease() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:fay;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var db=new JdbcTemplate(ds);var service=new QuantityAllocationService(ds,new DataSourceTransactionManager(ds));
        for(String ddl:List.of("outbound_order(outbound_order_id bigint primary key,warehouse_id bigint,client_id bigint,status varchar, cancel_requested boolean,number varchar)","outbound_order_line(outbound_order_line_id bigint primary key,outbound_order_id bigint,number varchar,item_id bigint,expected_quantity bigint,inventory_status_id bigint)","quantity_allocation_order(order_id bigint primary key)","quantity_allocation_line(order_line_id bigint primary key,order_id bigint,warehouse_id bigint,item_id bigint,inventory_status_id bigint,client_id bigint,demand bigint,held bigint,committed bigint,revision bigint)","quantity_allocation_request(request_id varchar primary key,order_id bigint,warehouse_id bigint,fingerprint varchar,result_json varchar,created_by varchar)","quantity_allocation_mutex(warehouse_id bigint primary key)","shipment_line(outbound_order_line_id bigint)"))db.execute("create table "+ddl);
        db.update("insert into outbound_order values(215,1,null,'OPEN',false,'TEST-REPLACEMENT')");
        db.update("insert into outbound_order_line values(274,215,'1',6847,1872,1)");
        db.update("insert into quantity_allocation_order values(215)");
        db.update("insert into quantity_allocation_line values(274,215,1,6847,1,0,1872,1872,0,0)");
        var em=mock(EntityManager.class);current=order(215L,274L,6847,1872);
        when(em.find(Order.class,215L,LockModeType.PESSIMISTIC_WRITE)).thenAnswer(i->current);
        inject(service,"enabled",true);inject(service,"summaryEnabled",true);inject(service,"em",em);
        inject(service,"picks",mock(PickService.class));inject(service,"users",mock(UserService.class));
        var rest=mock(RestTemplateProxy.class);when(rest.exchange(eq(Map.class),anyString(),any(),isNull())).thenReturn(Map.of("schema","quantity-capacity-v1","warehouseId",1,"itemId",8164,"inventoryStatusId",1,"clientId",0,"physicalQuantity",50000,"candidateCount",30,"eligibleCount",30));inject(service,"rest",rest);
        var aspect=new QuantityAllocationAspect();inject(aspect,"quantities",service);inject(aspect,"reservedOrderEdit",new ReservedOrderEdit(db,em));
        var controller=new OrderController();var orders=mock(OrderService.class);inject(controller,"orderService",orders);
        when(orders.addOrders(any())).thenAnswer(i->{Order o=i.getArgument(0);var l=o.getOrderLines().get(0);db.update("delete from outbound_order_line where outbound_order_id=215");l.setId(276L);db.update("insert into outbound_order_line values(276,215,'1',?,?,1)",l.getItemId(),l.getExpectedQuantity());return o;});
        var proxy=new AspectJProxyFactory(controller);proxy.addAspect(aspect);OrderController api=proxy.getProxy();
        try{api.addOrders(order(null,null,8164,44928));throw new AssertionError();}catch(RuntimeException e){check(e.getMessage().contains("1872"));}
        check(db.queryForObject("select held from quantity_allocation_line",Long.class)==1872);
        reserve(service,274,0,0);
        Order invalid=order(null,null,8164,44928);invalid.getOrderLines().get(0).setColor("restricted");
        try{api.addOrders(invalid);throw new AssertionError();}catch(RuntimeException e){check(e.getMessage().contains("reconciliation"));}
        check(db.queryForObject("select item_id from outbound_order_line",Long.class)==6847);
        current=api.addOrders(order(null,null,8164,44928));check(current.getId()==215);
        check(db.queryForObject("select count(*) from quantity_allocation_line where order_line_id=276 and demand=44928 and held=0 and committed=0",Integer.class)==1);
        reserve(service,276,44928,0);
        check(db.queryForObject("select held from quantity_allocation_line",Long.class)==44928);
        try{api.changeOrder(order(215L,276L,6847,1872));throw new AssertionError();}catch(RuntimeException e){check(e.getMessage().contains("44928"));}
        db.update("update quantity_allocation_line set held=0,committed=1 where order_line_id=276");
        try{api.changeOrder(order(215L,276L,6847,1872));throw new AssertionError();}catch(RuntimeException e){check(e.getMessage().contains("picked"));}
        db.update("insert into outbound_order values(216,1,null,'OPEN',false,'Classic')");
        Order classic=order(216L,277L,6847,80);classic.setNumber("Classic");
        when(orders.save(classic)).thenReturn(classic);
        check(api.changeOrder(classic)==classic);
        check(db.queryForObject("select count(*) from quantity_allocation_line where order_id=216",Integer.class)==0);
        System.out.println("PASS: POST and PUT hold guard, release, rollback, replacement ledger, native Allocate 44928.");
    }
}
