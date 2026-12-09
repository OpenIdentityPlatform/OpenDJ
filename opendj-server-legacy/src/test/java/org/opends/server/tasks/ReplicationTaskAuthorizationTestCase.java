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
 * information: "Portions copyright [year] [name of copyright owner]".
 *
 * Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.tasks;

import static java.util.concurrent.TimeUnit.HOURS;

import static org.forgerock.opendj.ldap.ModificationType.REPLACE;
import static org.forgerock.opendj.ldap.requests.Requests.newModifyRequest;
import static org.opends.messages.TaskMessages.ERR_TASK_REPLICATION_INSUFFICIENT_PRIVILEGES;
import static org.opends.server.TestCaseUtils.*;
import static org.opends.server.util.StaticUtils.formatDateTimeString;
import static org.testng.Assert.*;

import java.util.Date;

import org.forgerock.opendj.ldap.Connection;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.LDAPConnectionFactory;
import org.forgerock.opendj.ldap.LdapException;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.ldap.controls.ProxiedAuthV2RequestControl;
import org.forgerock.opendj.ldap.requests.ModifyRequest;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.backends.task.Task;
import org.opends.server.backends.task.TaskState;
import org.opends.server.core.DirectoryServer;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/** Tests authorization of pending replication task updates over LDAP. */
@Test(groups = { "precommit", "tasks" }, sequential = true)
public class ReplicationTaskAuthorizationTestCase extends DirectoryServerTestCase
{
  private static final String TASK_ID = "testModifyPendingReplicationTask";
  private static final DN TASK_DN = DN.valueOf("ds-task-id=" + TASK_ID + ",cn=Scheduled Tasks,cn=Tasks");
  private static final DN BIND_DN = DN.valueOf("cn=Task Update Operator,o=test");
  private static final DN AUTHORIZATION_DN = DN.valueOf("cn=Task Update Delegate,o=test");
  private static final String ALLOWED_TASK = "allowed-task:" + NoOpReplicationTask.class.getName();
  private static final String TASK_WRITE_ACI = "global-aci:(target = \"ldap:///" + TASK_DN + "\")"
      + "(targetattr = \"description\")(version 3.0; acl \"Modify test task description\"; "
      + "allow (write) userdn = \"ldap:///" + AUTHORIZATION_DN + "\";)";

  @BeforeClass
  public void setUp() throws Exception
  {
    startServer();
    initializeTestBackend(true);
    dsconfig("set-global-configuration-prop", "--add", ALLOWED_TASK);
    dsconfig("set-access-control-handler-prop", "--add", TASK_WRITE_ACI);

    String startTime = formatDateTimeString(new Date(System.currentTimeMillis() + HOURS.toMillis(1)));
    addEntries(
        "dn: " + BIND_DN,
        "objectClass: top",
        "objectClass: person",
        "cn: Task Update Operator",
        "sn: Operator",
        "userPassword: password",
        "ds-privilege-name: bypass-acl",
        "ds-privilege-name: proxied-auth",
        "ds-privilege-name: data-sync",
        "",
        "dn: " + AUTHORIZATION_DN,
        "objectClass: top",
        "objectClass: person",
        "cn: Task Update Delegate",
        "sn: Delegate",
        "",
        "dn: " + TASK_DN,
        "objectClass: top",
        "objectClass: ds-task",
        "objectClass: extensibleObject",
        "ds-task-id: " + TASK_ID,
        "ds-task-class-name: " + NoOpReplicationTask.class.getName(),
        "ds-task-scheduled-start-time: " + startTime,
        "description: original");
  }

  @AfterClass(alwaysRun = true)
  public void tearDown() throws Exception
  {
    dsconfig("set-access-control-handler-prop", "--remove", TASK_WRITE_ACI);
    dsconfig("set-global-configuration-prop", "--remove", ALLOWED_TASK);
    for (DN dn : new DN[] { TASK_DN, AUTHORIZATION_DN, BIND_DN })
    {
      if (DirectoryServer.entryExists(dn))
      {
        deleteEntry(dn);
      }
    }
  }

  @Test
  public void rejectPendingUpdateWithoutEffectiveReplicationPrivilege() throws Exception
  {
    try (LDAPConnectionFactory factory = new LDAPConnectionFactory("localhost", getServerLdapPort());
        Connection connection = factory.getConnection())
    {
      connection.bind(BIND_DN.toString(), "password".toCharArray());
      ModifyRequest request = newModifyRequest(TASK_DN)
          .addModification(REPLACE, "description", "updated")
          .addControl(ProxiedAuthV2RequestControl.newControl("dn:" + AUTHORIZATION_DN));

      LdapException rejection = expectThrows(LdapException.class, () -> connection.modify(request));
      assertEquals(rejection.getResult().getResultCode(), ResultCode.INSUFFICIENT_ACCESS_RIGHTS);
      assertEquals(rejection.getResult().getDiagnosticMessage(),
          ERR_TASK_REPLICATION_INSUFFICIENT_PRIVILEGES.get().toString());

      Task pending = TasksTestCase.getTask(TASK_DN);
      assertNotNull(pending);
      assertEquals(pending.getTaskState(), TaskState.WAITING_ON_START_TIME);
      assertEquals(pending.getTaskEntry().parseAttribute("description").asString(), "original");

      assertEquals(connection.modify(newModifyRequest(TASK_DN).addModification(REPLACE, "description", "updated"))
          .getResultCode(), ResultCode.SUCCESS);
    }
  }

  /** Exercises replication task authorization without executing any replication work. */
  public static final class NoOpReplicationTask extends ReplicationTask
  {
    @Override
    protected TaskState runTask()
    {
      return TaskState.COMPLETED_SUCCESSFULLY;
    }
  }
}
