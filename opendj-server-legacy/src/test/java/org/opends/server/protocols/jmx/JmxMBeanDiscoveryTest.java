/*
 * The contents of this file are subject to the terms of the Common Development and
 * Distribution License (the License). You may not use this file except in compliance with the
 * License.
 *
 * You can obtain a copy of the License at legal/CDDLv1.0.txt. See the License for the
 * specific language governing permission and limitations under the License.
 *
 * When distributing Covered Software, include this CDDL Header Notice in each file and include
 * the License file at legal/CDDLv1.0.txt. If applicable, add the following below the CDDL
 * Header, with the fields enclosed by brackets [] replaced by your own identifying
 * information: "Portions Copyright [year] [name of copyright owner]".
 *
 * Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.protocols.jmx;

import static org.opends.server.protocols.internal.InternalClientConnection.*;
import static org.testng.Assert.*;

import java.util.Map;

import javax.management.MBeanServerConnection;
import javax.management.MBeanServerDelegate;
import javax.management.NotificationListener;
import javax.management.ObjectInstance;
import javax.management.ObjectName;
import javax.management.Query;
import javax.management.QueryExp;
import javax.management.remote.JMXConnector;

import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.ResultCode;
import org.opends.server.TestCaseUtils;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** Tests remote MBean discovery by a read-only monitoring client. */
public class JmxMBeanDiscoveryTest extends JmxTestCase
{
  private static final String USER_DN = "cn=JMX Monitor,o=test";
  private static final String PASSWORD = "password";
  private static final ObjectName DELEGATE = MBeanServerDelegate.DELEGATE_NAME;

  @Override
  @BeforeClass
  public void setUp() throws Exception
  {
    super.setUp();
    TestCaseUtils.addEntries(
        "dn: " + USER_DN,
        "objectClass: top",
        "objectClass: person",
        "cn: JMX Monitor",
        "sn: Monitor",
        "userPassword: " + PASSWORD,
        "ds-privilege-name: jmx-read",
        "ds-pwp-password-policy-dn: cn=Clear UserPassword Policy,cn=Password Policies,cn=config");
  }

  /** Removes the monitoring account. */
  @AfterClass
  public void removeMonitoringUser() throws Exception
  {
    assertEquals(getRootConnection().processDelete(DN.valueOf(USER_DN)).getResultCode(), ResultCode.SUCCESS);
  }

  /** Covers unfiltered discovery and a standard JMX query expression. */
  @DataProvider(name = "discoveryQueries")
  public Object[][] discoveryQueries()
  {
    return new Object[][]
    {
      { null, true },
      { Query.eq(Query.attr("SpecificationName"), Query.value("Java Management Extensions")), true },
      { Query.eq(Query.attr("SpecificationName"), Query.value("unknown")), false }
    };
  }

  /** The remote query by name returns the delegate when it matches. */
  @Test(dataProvider = "discoveryQueries")
  public void queryNamesIncludesMatchingMBean(QueryExp query, boolean matches) throws Exception
  {
    try (OpendsJmxConnector connector = newMonitoringConnector())
    {
      connector.connect();
      assertEquals(connector.getMBeanServerConnection().queryNames(null, query).contains(DELEGATE), matches);
    }
  }

  /** The remote query for instances returns the delegate when it matches. */
  @Test(dataProvider = "discoveryQueries")
  public void queryMBeansIncludesMatchingMBean(QueryExp query, boolean matches) throws Exception
  {
    try (OpendsJmxConnector connector = newMonitoringConnector())
    {
      connector.connect();
      boolean containsDelegate = connector.getMBeanServerConnection().queryMBeans(null, query).stream()
          .map(ObjectInstance::getObjectName)
          .anyMatch(DELEGATE::equals);
      assertEquals(containsDelegate, matches);
    }
  }

  /** A monitoring client can subscribe to changes in registered MBeans. */
  @Test
  public void canSubscribeToMBeanRegistrationNotifications() throws Exception
  {
    try (OpendsJmxConnector connector = newMonitoringConnector())
    {
      connector.connect();
      MBeanServerConnection connection = connector.getMBeanServerConnection();
      NotificationListener listener = (notification, handback) -> { };
      connection.addNotificationListener(DELEGATE, listener, null, null);
      connection.removeNotificationListener(DELEGATE, listener);
    }
  }

  private OpendsJmxConnector newMonitoringConnector() throws Exception
  {
    Map<String, Object> env = Map.of(
        JMXConnector.CREDENTIALS, new String[] { USER_DN, PASSWORD },
        "jmx.remote.x.client.connection.check.period", 0);
    return new OpendsJmxConnector("localhost", TestCaseUtils.getServerJmxPort(), env);
  }
}
