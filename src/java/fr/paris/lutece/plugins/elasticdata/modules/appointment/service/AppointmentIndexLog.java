/*
 * Copyright (c) 2002-2021, City of Paris
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions
 * are met:
 *
 *  1. Redistributions of source code must retain the above copyright notice
 *     and the following disclaimer.
 *
 *  2. Redistributions in binary form must reproduce the above copyright notice
 *     and the following disclaimer in the documentation and/or other materials
 *     provided with the distribution.
 *
 *  3. Neither the name of 'Mairie de Paris' nor 'Lutece' nor the names of its
 *     contributors may be used to endorse or promote products derived from
 *     this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 *
 * License 1.0
 */
package fr.paris.lutece.plugins.elasticdata.modules.appointment.service;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.fasterxml.jackson.core.JsonProcessingException;

import fr.paris.lutece.plugins.libraryelastic.util.ElasticClientException;
import fr.paris.lutece.portal.service.daemon.AppDaemonService;
import fr.paris.lutece.portal.service.util.RepeatedErrorLog;
import fr.paris.lutece.util.httpaccess.InvalidResponseStatus;

/**
 * Logs the failed writes of the appointments and of their slots in Elasticsearch. The failed writes stay in the queue of
 * {@link PendingIndexActions} and {@link AppointmentIndexReplayDaemon} does them again: the lines say that the index is not up to date meanwhile. The messages of the exceptions hold the URL, they are written at the DEBUG level.
 */
final class AppointmentIndexLog
{
    private static final Logger LOGGER = LogManager.getLogger( );
    private static final RepeatedErrorLog REPEATED_ERRORS = new RepeatedErrorLog( LOGGER );
    private static final String KEY_OUTAGE = "appointment.elastic.outage";
    private static final String KEY_REFUSED = "appointment.elastic.refused.";
    private static final String KEY_DOCUMENT = "appointment.elastic.document.";
    private static final String REPAIR = "it stays in the queue and is tried again";
    /** Elasticsearch is not called again by the events during this time after an outage is noticed, the updates only go to the queue */
    private static final long PAUSE_NANOS = TimeUnit.SECONDS.toNanos( 30 );
    private static final Set<Integer> GATEWAY_STATUS = Set.of( 502, 503, 504 );

    /** Wakes up the daemon that does the pending updates (replaced by a test double in the unit tests) */
    static Runnable _wakeUp = ( ) -> AppDaemonService.signalDaemon( AppointmentIndexReplayDaemon.ID );

    /** The operations: a refusal lasts until the same operation succeeds */
    enum Operation
    {
        SLOT_WRITE, SLOT_REMOVAL, APPOINTMENT_WRITE, APPOINTMENT_REMOVAL, HISTORY_WRITE, HISTORY_REMOVAL
    }

    /** The keys of the refusals that last, for each operation */
    private static final Map<Operation, Set<String>> CURRENT_REFUSALS = new ConcurrentHashMap<>( );

    /** The number of failed writes */
    private static final AtomicLong FAILURES = new AtomicLong( );

    /** When the last call that met an outage failed, null when Elasticsearch answers */
    private static volatile Long _lOutage;

    /** Private constructor */
    private AppointmentIndexLog( )
    {
    }

    /**
     * Logs a failed write
     *
     * @param operation
     *            the operation
     * @param strWhat
     *            what is not written, with its identifier
     * @param e
     *            the failure
     */
    static void failed( Operation operation, String strWhat, ElasticClientException e )
    {
        FAILURES.incrementAndGet( );
        int nStatus = status( e );
        String strReason = reason( e );
        LOGGER.debug( "Failed write in Elasticsearch: {}", strWhat, e );

        if ( isOutage( e ) )
        {
            _lOutage = System.nanoTime( );
            REPEATED_ERRORS.errorWithoutException( KEY_OUTAGE, "Elasticsearch cannot be reached (" + strReason + ") : " + strWhat
                    + " not updated in the index, " + REPAIR + ".", e );
        }
        else
            if ( nStatus > 0 )
            {
                String strKey = KEY_REFUSED + operation + "." + nStatus;
                CURRENT_REFUSALS.computeIfAbsent( operation, key -> ConcurrentHashMap.newKeySet( ) ).add( strKey );
                REPEATED_ERRORS.errorWithoutException( strKey, "Elasticsearch refused a write (" + strReason + ") : " + strWhat
                        + " not updated in the index, " + REPAIR + ". Check the URL, the account and the index.", e );
            }
            else
            {
                // for instance a document that cannot be written in JSON : it fails at each run of the daemon
                REPEATED_ERRORS.errorWithoutException( KEY_DOCUMENT + operation, "Error indexing in Elasticsearch (" + strReason + ") : " + strWhat
                        + " not updated in the index, " + REPAIR, e );
            }
    }

    /**
     * Tells that the daemon did all the updates of a run : the next error that is neither an outage nor a refusal is written at once. The success of another
     * document does not tell it.
     */
    static void endDocumentErrors( )
    {
        for ( Operation operation : Operation.values( ) )
        {
            REPEATED_ERRORS.end( KEY_DOCUMENT + operation );
        }
    }

    /**
     * @param e
     *            an error of the client of Elasticsearch
     * @return its cause for a line of the log : the HTTP status, or else the class and the place
     */
    static String reason( ElasticClientException e )
    {
        int nStatus = status( e );
        return nStatus > 0 ? "status " + nStatus : RepeatedErrorLog.describe( e );
    }

    /**
     * Logs a failed removal: the document stays searchable, so each one is named
     *
     * @param operation
     *            the operation
     * @param strWhat
     *            what is not removed, with its identifier
     * @param e
     *            the failure
     */
    static void removalFailed( Operation operation, String strWhat, ElasticClientException e )
    {
        failed( operation, strWhat, e );
        LOGGER.warn( "Removed but still in the Elasticsearch index: {}, {}.", strWhat, REPAIR );
    }

    /**
     * Tells that Elasticsearch did an operation: the outage is over, and the refusals of this operation. The daemon does not wake itself up here : as long as the
     * reindexing of a form is refused, its slots are written at each run, and each run would start another one.
     *
     * @param operation
     *            the operation
     */
    static void answered( Operation operation )
    {
        boolean bOutage = _lOutage != null;
        _lOutage = null;
        long lCount = REPEATED_ERRORS.end( KEY_OUTAGE );
        Set<String> setKeys = CURRENT_REFUSALS.remove( operation );

        if ( setKeys != null )
        {
            lCount += setKeys.stream( ).mapToLong( REPEATED_ERRORS::end ).sum( );
        }

        if ( lCount > 0 )
        {
            LOGGER.info( "Elasticsearch answers again after {} failed write(s) on this instance, the pending updates of the appointment index are done now", lCount );
        }
        if ( ( bOutage || lCount > 0 ) && !AppointmentIndexReplayService.isReplaying( ) )
        {
            _wakeUp.run( );
        }
    }

    /**
     * @param e
     *            an error of the client of Elasticsearch
     * @return the HTTP status of the answer that caused it, 0 when there is none
     */
    private static int status( ElasticClientException e )
    {
        InvalidResponseStatus refusal = ExceptionUtils.throwableOfType( e, InvalidResponseStatus.class );
        return refusal == null ? 0 : refusal.getResponseStatus( );
    }

    /**
     * @param e
     *            the failure of a call
     * @return whether Elasticsearch cannot be reached : another call would wait for its timeout too. A document that cannot be written in JSON is not an outage,
     *         although its error is an IOException.
     */
    static boolean isOutage( ElasticClientException e )
    {
        int nStatus = status( e );
        return GATEWAY_STATUS.contains( nStatus ) || ( nStatus == 0 && ExceptionUtils.indexOfType( e, IOException.class ) >= 0
                && ExceptionUtils.indexOfType( e, JsonProcessingException.class ) < 0 );
    }

    /** @return the number of failed writes of this instance */
    static long getFailures( )
    {
        return FAILURES.get( );
    }

    /** @return whether the last call met an outage */
    static boolean isOutage( )
    {
        return _lOutage != null;
    }

    /** @return whether an event must leave its update to the queue : an outage was noticed a moment ago, each call would wait for its timeout */
    static boolean isPaused( )
    {
        Long lOutage = _lOutage;
        return lOutage != null && System.nanoTime( ) - lOutage < PAUSE_NANOS;
    }
}
