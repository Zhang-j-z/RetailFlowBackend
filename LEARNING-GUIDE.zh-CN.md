# RetailFlow 结账与作废学习指南

本练习基于 [RetailFlowBackend](https://github.com/mayankgupta-001/RetailFlowBackend) 的 [fe0cfcf 提交](https://github.com/mayankgupta-001/RetailFlowBackend/tree/fe0cfcf7bde0f02f6249b860ba300c38af1939be)。仓库于 2026 年 8 月创建，采用 MIT 许可证。原项目使用 Java 25、Spring Boot 4.1、Spring Data JPA 和 PostgreSQL。练习分支包含作废并发改造、集成测试和 H2 本地演示配置。

## 第一步 从结账走到库存

```
收银员提交商品编号和数量
  → SaleController.checkout 接收请求
  → SaleService.checkout 合并重复商品，按商品 ID 排序并加行锁
  → 用数据库价格算小计、折扣和税额，构造销售明细
  → InventoryService.adjustStock 扣库存并写流水
  → 保存销售单和明细，提交事务
  → 返回订单 ID、发票号及明细
```

数据主要落到四张表。**products** 保存当前库存和商品价格，**sales** 保存销售单总额和作废标志，**sale_items** 保存每行商品及成交时的价格快照，**inventory_logs** 记录每次的变动和库存前后值。

你在任务管理器里用过事务回滚。这里是同一个概念扩大到多张表。结账中的扣库存、库存流水、发票编号更新和销售记录共享一个事务，中途失败时这些写入一起回滚。

## 第二步 看懂作废为什么要锁销售单

假设结账前有 10 件商品，卖出 2 件后库存是 8。管理员作废这笔销售，需要把 2 件放回库存、写一条入库流水、把销售单的 voided 设为 true。同一笔销售发生重复作废时，正确的库存仍然是 10。

改造前，作废方法在普通查询后检查状态，再去恢复商品库存。商品行锁会让两次库存修改依次执行，但两次请求可能已经分别读到了尚未作废的销售状态。

改造后，作废事务先用 for-update 查询锁住对应的 **sales** 行，再检查 voided。第一个请求持锁期间，第二个请求必须等。第一个请求提交后，第二个请求读取到 voided=true，沿用现有契约返回 HTTP 400，库存和流水都只改变一次。

- `SaleRepository.findByIdForUpdate` 使用 `PESSIMISTIC_WRITE`，锁随事务提交或回滚释放。
- `SaleService.voidSale` 在同一个事务中回补库存、写流水、更新作废标志。涉及多件商品时，按商品 ID 升序拿锁，与结账方法一致，减少因锁顺序相反造成死锁的机会。
- `SaleVoidConcurrencyTest` 使用两个线程、独立数据库事务和真实 H2 数据库。测试让第一个请求完成业务代码但暂缓提交，再启动第二个请求，核对等待行为、最终库存、作废状态和入库流水数量。

## 第三步 在 Windows 跑一遍

用 IntelliJ IDEA 打开解压后的根目录，把 Project SDK 和 Maven Runner JDK 设为 **Java 25**。在项目根目录打开 PowerShell，运行下列命令。首次运行 Maven 需要联网。demo 配置在本机监听，数据存于 H2 内存库。

```powershell
java -version
$env:ADMIN_USERNAME = 'demo-admin'
$env:ADMIN_PASSWORD = 'RetailFlow-local-only-2026'
$env:JWT_SECRET = ([guid]::NewGuid().ToString('N') + [guid]::NewGuid().ToString('N'))
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=demo" "-Dspring-boot.run.arguments=--server.port=18080"
```

在另一个 PowerShell 窗口运行。示例会登录本地演示账号，创建商品、结账和作废。

```powershell
$base = 'http://127.0.0.1:18080/api'
$loginBody = @{ username = 'demo-admin'; password = 'RetailFlow-local-only-2026' } | ConvertTo-Json
$login = Invoke-RestMethod "$base/auth/login" -Method Post -Body $loginBody -ContentType 'application/json'
$headers = @{ Authorization = "Bearer $($login.token)" }

$productBody = @{ name = 'Demo tea'; sellingPrice = 10; stock = 10; minStock = 0 } | ConvertTo-Json
$product = Invoke-RestMethod "$base/products" -Method Post -Headers $headers -Body $productBody -ContentType 'application/json'

$cart = @{ items = @(@{ productId = $product.id; quantity = 2 }); paymentMethod = 'CASH' } |
    ConvertTo-Json -Depth 4
$sale = Invoke-RestMethod "$base/sales/checkout" -Method Post -Headers $headers -Body $cart -ContentType 'application/json'
$sale | Select-Object id, invoiceNumber, total, voided
(Invoke-RestMethod "$base/products/$($product.id)" -Headers $headers).stock

Invoke-RestMethod "$base/sales/$($sale.id)/void" -Method Post -Headers $headers |
    Select-Object id, invoiceNumber, voided
(Invoke-RestMethod "$base/products/$($product.id)" -Headers $headers).stock

Invoke-RestMethod "$base/inventory/logs/product/$($product.id)" -Headers $headers |
    Select-Object type, quantity, previousStock, newStock, reason
```

预期结账总额是 20，库存从 10 变为 8。作废返回 voided=true，库存回到 10。流水包含一次扣减和一次回补。再次作废同一笔销售会收到 400。要观察两个事务如何重叠，运行集成测试。

```powershell
.\mvnw.cmd "-Dtest=SaleVoidConcurrencyTest" test
.\mvnw.cmd test
```

## 第四步 带着问题读代码

Java 代码在 `src/main/java/com/creator/RetailFlow` 下。先在 `SaleController.checkout`、`SaleService.checkout` 和 `InventoryService.adjustStock` 下断点，观察请求的商品、数据库中的库存和新建的销售明细。然后在 `SaleService.voidSale` 下断点，看看锁位于哪一步。看集成测试时，先找第一个事务在哪一行等待，再找主测试线程在哪一行准许提交。

试着脱稿回答三个问题。

1. 两个请求都会被商品行锁排队，为什么仍然要锁销售单？因为是否需要回补是销售单的状态判断，商品锁只保护库存数值。
2. 先回补库存、再更新销售状态，中间发生异常怎么办？回补、库存流水和销售状态处于同一事务，异常会触发回滚。
3. 锁的代价是什么？同一销售单上的作废会串行等待。不同销售单可以分别处理，涉及同一件商品时还要竞争商品行锁。

## 做一项你自己的改动

给作废接口增加一个可选的 `reason` 字段。保留旧调用方式。提供原因时，去首尾空格后写入每条回补流水，并保留发票号。空白原因沿用原有流水文本，超过 120 字符返回 400，库存和销售状态都不变。可以给测试起名 `writesVoidReasonToInventoryLogs` 和 `rejectsOverlongVoidReasonWithoutRestocking`。

面试时可以先点明这是基于开源 RetailFlow 的二次开发，再从你亲手实现并验证的改动讲起。最短的讲法是「业务预期 → 失败场景 → 锁和事务的位置 → 测试怎么证明」。
