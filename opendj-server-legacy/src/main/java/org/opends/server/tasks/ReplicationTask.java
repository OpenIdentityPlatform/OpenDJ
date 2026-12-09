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

import static org.opends.messages.TaskMessages.ERR_TASK_REPLICATION_INSUFFICIENT_PRIVILEGES;

import org.forgerock.opendj.ldap.ResultCode;
import org.opends.server.api.ClientConnection;
import org.opends.server.backends.task.Task;
import org.opends.server.types.DirectoryException;
import org.opends.server.types.Operation;
import org.opends.server.types.Privilege;

/** Base class for tasks that administer replication. */
abstract class ReplicationTask extends Task
{
  @Override
  protected final void authorizeSubmission(Operation operation) throws DirectoryException
  {
    ClientConnection connection = operation.getClientConnection();
    // Directory Manager and global administrators already have CONFIG_WRITE by default.
    if (!connection.hasPrivilege(Privilege.DATA_SYNC, operation)
        && !connection.hasPrivilege(Privilege.CONFIG_WRITE, operation))
    {
      throw new DirectoryException(ResultCode.INSUFFICIENT_ACCESS_RIGHTS,
          ERR_TASK_REPLICATION_INSUFFICIENT_PRIVILEGES.get());
    }
  }
}
