// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package demo;
import jakarta.persistence.*;
@Entity @Table(name = "orders") public class Orders {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) Long id; String customer; java.math.BigDecimal total;
  protected Orders() {} public Orders(String c, java.math.BigDecimal t) { customer = c; total = t; }
  public String getCustomer() { return customer; }
}
