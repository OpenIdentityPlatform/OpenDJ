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
 * Copyright 2008-2009 Sun Microsystems, Inc.
 * Portions Copyright 2013-2016 ForgeRock AS.
 * Portions Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.snmp;

import static org.opends.messages.ProtocolMessages.*;
import static org.opends.server.snmp.SNMPConnectionHandlerDefinitions.SNMP_DOMAIN;

import java.io.File;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;

import javax.management.MBeanServer;
import javax.management.MBeanServerDelegate;
import javax.management.ObjectName;

import com.sun.management.comm.CommunicatorServer;
import com.sun.management.comm.SnmpAdaptorServer;
import com.sun.management.comm.SnmpV3AdaptorServer;
import com.sun.management.snmp.InetAddressAcl;
import com.sun.management.snmp.SnmpEngineParameters;

import org.forgerock.i18n.slf4j.LocalizedLogger;
import org.forgerock.opendj.config.server.ConfigChangeResult;
import org.forgerock.opendj.server.config.server.SNMPConnectionHandlerCfg;
import org.opends.server.core.DirectoryServer;
import org.opends.server.types.HostPort;
import org.opends.server.types.InitializationException;
import org.opends.server.util.StaticUtils;

/** Loads the OpenDMK classes only once the runtime is available to the handler. */
public class SNMPClassLoaderProvider {
    private static final LocalizedLogger logger = LocalizedLogger.getLoggerForThisClass();

    private final List<SnmpV3AdaptorServer> adaptors = new ArrayList<>();
    private final List<ObjectName> registeredNames = new ArrayList<>();
    private volatile List<HostPort> listeners = List.of();
    private List<InetAddress> listenAddresses;
    private SNMPConnectionHandlerCfg currentConfig;
    private MBeanServer server;
    private DIRECTORY_SERVER_MIBImpl dsMib;
    private ObjectName usmObjName;
    private SnmpAdaptorServer trapSender;

    /**
     * Initializes the SNMP agent.
     *
     * @param configuration the handler configuration
     * @throws Exception if the agent cannot be started
     */
    public void initializeConnectionHandler(SNMPConnectionHandlerCfg configuration) throws Exception {
        server = DirectoryServer.getJMXMBeanServer();
        // The listen addresses are fixed at creation, even when a port change restarts the adaptors.
        listenAddresses = List.copyOf(configuration.getListenAddress());
        start(configuration, true);
    }

    List<HostPort> getListeners() {
        return listeners;
    }

    /**
     * Applies a change to the SNMP handler.
     *
     * @param configuration the new configuration
     * @return the result of applying the change
     */
    public ConfigChangeResult applyConfigurationChange(SNMPConnectionHandlerCfg configuration) {
        ConfigChangeResult result = new ConfigChangeResult();
        if (currentConfig.getListenPort() != configuration.getListenPort()) {
            boolean trapPortChanged = currentConfig.getTrapPort() != configuration.getTrapPort();
            close();
            try {
                start(configuration, trapPortChanged);
            } catch (Exception ex) {
                logger.traceException(ex);
                result.setResultCode(DirectoryServer.getCoreConfigManager().getServerErrorResultCode());
                result.addMessage(ERR_SNMP_CONNHANDLER_BAD_CONFIGURATION.get());
            }
        } else if (currentConfig.isRegisteredMbean() != configuration.isRegisteredMbean()) {
            result.setAdminActionRequired(true);
        }
        return result;
    }

    /**
     * Returns the name of the USM MIB registered with the directory server.
     *
     * @return the USM MIB object name, or null if registration is disabled
     */
    public ObjectName getUsmMIBName() {
        return usmObjName;
    }

    private void start(SNMPConnectionHandlerCfg configuration, boolean sendTrap) throws Exception {
        currentConfig = configuration;
        File file = StaticUtils.getFileForPath(configuration.getSecurityAgentFile());
        if (!file.isFile()) {
            throw new InitializationException(ERR_SNMP_CONNHANDLER_BAD_CONFIGURATION.get());
        }
        System.setProperty("jdmk.security.file", file.getAbsolutePath());

        InetAddressAcl acl = new SNMPInetAddressAcl(configuration);
        int port = configuration.getListenPort();
        List<HostPort> bound = new ArrayList<>();
        try {
            for (InetAddress address : listenAddresses) {
                SnmpEngineParameters parameters = new SnmpEngineParameters();
                parameters.activateEncryption();
                parameters.setUserAcl(new SNMPUserAcl(configuration));
                // With no explicit address OpenDMK derives its default engine ID from the local host.
                SnmpV3AdaptorServer adaptor = new SnmpV3AdaptorServer(parameters, null, acl, port,
                        address.isAnyLocalAddress() ? null : address);
                adaptor.enableCommunityStringAtContext();
                adaptor.setTrapPort(configuration.getTrapPort());
                adaptors.add(adaptor);
                adaptor.start();
                // OpenDMK retries a failed bind for five seconds.
                if (!adaptor.waitState(CommunicatorServer.ONLINE, 10000)) {
                    throw new InitializationException(ERR_CONNHANDLER_CANNOT_BIND.get(
                            "SNMP", configuration.dn(), address.getHostAddress(), port, adaptor.getStateString()));
                }
                bound.add(new HostPort(address.getHostAddress(), port));
            }

            registerMibs(configuration);

            // OpenDMK binds outgoing traps to the adaptor's listen address, too. A sender that
            // is never started lets the OS choose the route and sends just once per destination.
            if (checkTrapsDestinations(configuration.getTrapsDestination())) {
                trapSender = new SnmpAdaptorServer(acl);
                trapSender.setTrapPort(configuration.getTrapPort());
                if (sendTrap) {
                    sendTrap();
                }
            } else {
                logger.error(ERR_SNMP_CONNHANDLER_NO_VALID_TRAP_DESTINATIONS);
            }
            listeners = List.copyOf(bound);
        } catch (Exception ex) {
            close();
            throw ex;
        }
    }

    private void registerMibs(SNMPConnectionHandlerCfg configuration) throws Exception {
        ObjectName mibName = new ObjectName(SNMP_DOMAIN + "class=DIRECTORY_SERVER_MIB");
        dsMib = new DIRECTORY_SERVER_MIBImpl(configuration.isRegisteredMbean(), mibName);
        dsMib.preRegister(server, mibName);
        registeredNames.add(dsMib.getObjectName());

        for (int i = 0; i < adaptors.size(); i++) {
            SnmpV3AdaptorServer adaptor = adaptors.get(i);
            if (configuration.isRegisteredMbean()) {
                // OpenDMK uses fixed JMX names for the USM groups. Export them only once.
                if (i == 0) {
                    registerUsmMib(adaptor);
                } else {
                    adaptor.registerUsmMib();
                }
            }
            // setSnmpAdaptor would remove the directory MIB from the previous adaptor.
            adaptor.addMib(dsMib, configuration.getCommunity());
            String name = SNMP_DOMAIN + "class=SnmpAdaptorServer,protocol=snmp,port=" + configuration.getListenPort();
            if (i > 0) {
                name += ",address=" + ObjectName.quote(listenAddresses.get(i).getHostAddress());
            }
            registeredNames.add(server.registerMBean(adaptor, new ObjectName(name)).getObjectName());
        }
    }

    private void registerUsmMib(SnmpV3AdaptorServer adaptor) throws Exception {
        // OpenDMK registers groups and user rows under the engine ID. Unregistering the
        // parent alone leaves these behind and prevents a restart with the same engine ID.
        ObjectName children = new ObjectName(adaptor.getEngineId() + "/*:*");
        Set<ObjectName> existing = server.queryNames(children, null);
        try {
            usmObjName = new ObjectName(SNMP_DOMAIN + "type=USM_MIB");
            adaptor.registerUsmMib(server, usmObjName);
            registeredNames.add(usmObjName);
        } finally {
            Set<ObjectName> added = server.queryNames(children, null);
            added.removeAll(existing);
            registeredNames.addAll(added);
        }
    }

    private void sendTrap() throws Exception {
        trapSender.snmpV1Trap(null, currentConfig.getTrapsCommunity(), 0, 0, null);
    }

    /** Sends the shutdown notification and releases all listeners and MBeans. */
    public void finalizeConnectionHandler() {
        try {
            if (trapSender != null) {
                sendTrap();
            }
        } catch (Exception ex) {
            logger.traceException(ex);
        } finally {
            close();
        }
    }

    private void close() {
        listeners = List.of();
        trapSender = null;
        for (SnmpV3AdaptorServer adaptor : adaptors) {
            adaptor.stop();
            adaptor.waitState(CommunicatorServer.OFFLINE, 5000);
        }
        adaptors.clear();
        if (dsMib != null && dsMib.getMib() != null) {
            try {
                server.removeNotificationListener(MBeanServerDelegate.DELEGATE_NAME, dsMib.getMib());
            } catch (Exception ex) {
                logger.traceException(ex);
            }
            if (currentConfig.isRegisteredMbean()) {
                registeredNames.addAll(dsMib.getMib().getEntriesObjectNames());
            }
        }
        dsMib = null;
        usmObjName = null;
        for (ObjectName name : registeredNames) {
            try {
                server.unregisterMBean(name);
            } catch (Exception ex) {
                logger.traceException(ex);
            }
        }
        registeredNames.clear();
    }

    private boolean checkTrapsDestinations(SortedSet<String> destinations) {
        // If the traps destinations is empty, the traps have to be sent
        // to localhost
        if ((destinations == null) || (destinations.isEmpty())) {
            return true;
        }

        boolean found = false;
        for (String dest : destinations) {
            try {
                InetAddress.getByName(dest);
                found = true;
            } catch (UnknownHostException ex) {
                logger.error(ERR_SNMP_CONNHANDLER_TRAPS_DESTINATION, dest);
            }
        }
        return found;
    }
}

