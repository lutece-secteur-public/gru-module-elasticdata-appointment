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

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import fr.paris.lutece.plugins.libraryelastic.util.ElasticClientException;
import fr.paris.lutece.portal.service.util.RepeatedErrorLog;
import fr.paris.lutece.util.httpaccess.InvalidResponseStatus;

/**
 * Logs the failed writes of the appointments and of their slots in Elasticsearch. The module writes the index at each event and keeps no list of the failed
 * writes: the lines say that the index is not up to date and how to repair it. The messages of the exceptions hold the URL, they are written at the DEBUG level.
 */
final class AppointmentIndexLog
{
    private static final Logger LOGGER = LogManager.getLogger( );
    private static final RepeatedErrorLog REPEATED_ERRORS = new RepeatedErrorLog( LOGGER );
    private static final String KEY_OUTAGE = "appointment.elastic.outage";
    private static final String KEY_REFUSED = "appointment.elastic.refused.";
    private static final String REPAIR = "run a full indexing with reset";
    private static final Set<Integer> GATEWAY_STATUS = Set.of( 502, 503, 504 );

    /** The operations: a refusal lasts until the same operation succeeds */
    enum Operation
    {
        SLOT_WRITE, SLOT_REMOVAL, APPOINTMENT_WRITE, APPOINTMENT_REMOVAL, HISTORY_WRITE, HISTORY_REMOVAL
    }

    /** The keys of the refusals that last, for each operation */
    private static final Map<Operation, Set<String>> CURRENT_REFUSALS = new ConcurrentHashMap<>( );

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
        InvalidResponseStatus refusal = ExceptionUtils.throwableOfType( e, InvalidResponseStatus.class );
        int nStatus = refusal == null ? 0 : refusal.getResponseStatus( );
        String strReason = nStatus > 0 ? "status " + nStatus : RepeatedErrorLog.describe( e );
        LOGGER.debug( "Failed write in Elasticsearch: {}", strWhat, e );

        if ( GATEWAY_STATUS.contains( nStatus ) || ( nStatus == 0 && ExceptionUtils.indexOfType( e, IOException.class ) >= 0 ) )
        {
            REPEATED_ERRORS.errorWithoutException( KEY_OUTAGE, "Elasticsearch cannot be reached (" + strReason + ") : " + strWhat
                    + " not updated in the index. The changes made during the outage are not indexed again: once it answers, " + REPAIR + ".", e );
        }
        else
            if ( nStatus > 0 )
            {
                String strKey = KEY_REFUSED + operation + "." + nStatus;
                CURRENT_REFUSALS.computeIfAbsent( operation, key -> ConcurrentHashMap.newKeySet( ) ).add( strKey );
                REPEATED_ERRORS.errorWithoutException( strKey, "Elasticsearch refused a write (" + strReason + ") : " + strWhat
                        + " not updated in the index. Check the URL, the account and the index, then " + REPAIR + ".", e );
            }
            else
            {
                LOGGER.error( "Error indexing in Elasticsearch ({}) : {} not updated in the index", strReason, strWhat );
            }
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
        LOGGER.warn( "Removed but still in the Elasticsearch index: {}. To take it off, {}.", strWhat, REPAIR );
    }

    /**
     * Tells that Elasticsearch did an operation: the outage is over, and the refusals of this operation
     *
     * @param operation
     *            the operation
     */
    static void answered( Operation operation )
    {
        long lCount = REPEATED_ERRORS.end( KEY_OUTAGE );
        Set<String> setKeys = CURRENT_REFUSALS.remove( operation );

        if ( setKeys != null )
        {
            lCount += setKeys.stream( ).mapToLong( REPEATED_ERRORS::end ).sum( );
        }

        if ( lCount > 0 )
        {
            LOGGER.warn( "Elasticsearch answers again after {} failed write(s) on this instance. The appointment index is not up to date: {}.", lCount, REPAIR );
        }
    }
}
