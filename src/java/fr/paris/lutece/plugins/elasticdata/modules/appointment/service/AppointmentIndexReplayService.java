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

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import fr.paris.lutece.plugins.appointment.service.AppointmentService;
import fr.paris.lutece.plugins.appointment.service.FormService;
import fr.paris.lutece.plugins.elasticdata.business.IndexerAction;
import fr.paris.lutece.portal.service.util.RepeatedErrorLog;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Does again the updates of the indexes that failed. Each one reads the current data : what no longer exists is removed from the index, so that the order of
 * the updates does not matter, and two instances may do the same one.
 */
@ApplicationScoped
public class AppointmentIndexReplayService
{
    private static final Logger LOGGER = LogManager.getLogger( );
    private static final RepeatedErrorLog REPEATED_ERRORS = new RepeatedErrorLog( LOGGER );
    private static final String KEY_ACTION = "appointment.elastic.action";
    /** the run stops there : the cause is then probably the same for all, and the next run starts with other updates */
    private static final int MAX_FAILURES = 20;

    /** the thread that does the pending updates, null when none */
    private static volatile Thread _replaying;

    /** the runs with failures since the last one without */
    private int _nFailedRuns;

    @Inject
    private AppointmentDataSource _appointmentDataSource;
    @Inject
    private AppointmentHistoryDataSource _appointmentHistoryDataSource;
    @Inject
    private AppointmentSlotDataSource _appointmentSlotDataSource;
    @Inject
    private IndexingAppointmentService _indexingAppointmentService;

    /**
     * Does the pending updates
     *
     * @return the logs of the run
     */
    public synchronized String replay( )
    {
        List<IndexerAction> listActions = new ArrayList<>( PendingIndexActions.list( ) );
        if ( listActions.isEmpty( ) )
        {
            return "No pending update";
        }

        // an update always refused must not keep the others behind it
        Collections.shuffle( listActions );
        int nDone = 0;
        int nFailed = 0;
        for ( IndexerAction action : listActions )
        {
            if ( replay( action ) )
            {
                nDone += PendingIndexActions.isPending( action.getIdResource( ) ) ? 0 : 1;
            }
            else
            {
                nFailed++;
                if ( AppointmentIndexLog.isOutage( ) || nFailed >= MAX_FAILURES )
                {
                    break;
                }
            }
        }

        int nPending = PendingIndexActions.list( ).size( );
        if ( nFailed > 0 )
        {
            // once by run of the daemon
            _nFailedRuns++;
            LOGGER.warn( "The appointment indexes of Elasticsearch are not up to date : {} update(s) pending, tried again at the next run of the daemon", nPending );
        }
        else
            if ( nDone > 0 )
            {
                REPEATED_ERRORS.end( KEY_ACTION );
                LOGGER.info( "{} pending update(s) of the appointment indexes of Elasticsearch processed, after {} failed run(s) on this instance", nDone, _nFailedRuns );
                _nFailedRuns = 0;
            }
        return nDone + " update(s) done, " + nFailed + " failed, " + nPending + " pending";
    }

    /**
     * Does an update
     *
     * @param action
     *            the action
     * @return false if it failed ; true otherwise, although an indexing already in progress may still have to do it
     */
    private boolean replay( IndexerAction action )
    {
        long lFailures = AppointmentIndexLog.getFailures( );
        _replaying = Thread.currentThread( );
        try
        {
            index( PendingIndexActions.split( action.getIdResource( ) ), action );
        }
        catch( RuntimeException e )
        {
            LOGGER.debug( "The update {} of the index failed", action.getIdResource( ), e );
            REPEATED_ERRORS.errorWithoutException( KEY_ACTION, "The update " + action.getIdResource( ) + " of the appointment indexes failed ("
                    + RepeatedErrorLog.describe( e ) + ")", e );
            return false;
        }
        finally
        {
            _replaying = null;
        }
        return AppointmentIndexLog.getFailures( ) == lFailures;
    }

    /** @return whether the current thread does the pending updates */
    static boolean isReplaying( )
    {
        return Thread.currentThread( ) == _replaying;
    }

    /**
     * Does the update of a key
     *
     * @param key
     *            the type and the parts of the key
     * @param action
     *            the action
     */
    void index( String [ ] key, IndexerAction action )
    {
        if ( !isReadable( key ) )
        {
            LOGGER.warn( "Unknown update of the appointment indexes, removed from the queue : {}", action.getIdResource( ) );
            PendingIndexActions.done( List.of( action.getId( ) ) );
            return;
        }
        int nId = Integer.parseInt( key [1] );
        switch( key [0] )
        {
            case PendingIndexActions.SLOT:
                IndexingSlotService.indexSlot( nId, _appointmentSlotDataSource );
                break;
            case PendingIndexActions.FORM:
                if ( IndexingSlotService._formExists.test( nId ) )
                {
                    IndexingSlotService.indexForm( _appointmentSlotDataSource, FormService.buildAppointmentFormWithoutReservationRule( nId ) );
                }
                else
                {
                    IndexingSlotService.deleteSlotsForm( _appointmentSlotDataSource, nId );
                }
                break;
            case PendingIndexActions.RANGE:
                if ( IndexingSlotService._formExists.test( nId ) )
                {
                    IndexingSlotService.indexFormByDateRange( _appointmentSlotDataSource, FormService.buildAppointmentFormWithoutReservationRule( nId ),
                            LocalDate.parse( key [2] ), LocalDate.parse( key [3] ) );
                }
                else
                {
                    PendingIndexActions.record( PendingIndexActions.key( PendingIndexActions.FORM, nId ) );
                    PendingIndexActions.done( List.of( action.getId( ) ) );
                    IndexingSlotService.deleteSlotsForm( _appointmentSlotDataSource, nId );
                }
                break;
            case PendingIndexActions.APPOINTMENT:
            case PendingIndexActions.HISTORY:
                indexAppointment( PendingIndexActions.HISTORY.equals( key [0] ), nId );
                break;
            default:
                LOGGER.warn( "Unknown update of the appointment indexes, removed from the queue : {}", action.getIdResource( ) );
                PendingIndexActions.done( List.of( action.getId( ) ) );
        }
    }

    /** A key that cannot be read would fail at each run */
    private static boolean isReadable( String [ ] key )
    {
        try
        {
            Integer.parseInt( key [1] );
            if ( PendingIndexActions.RANGE.equals( key [0] ) )
            {
                LocalDate.parse( key [2] );
                LocalDate.parse( key [3] );
            }
            return true;
        }
        catch( NumberFormatException | DateTimeParseException | ArrayIndexOutOfBoundsException e )
        {
            LOGGER.debug( "Unreadable key", e );
            return false;
        }
    }

    /**
     * Updates an appointment from its current data, or removes it from the indexes when it no longer exists
     *
     * @param bHistory
     *            true to update its state and its history too
     * @param nIdAppointment
     *            the id of the appointment
     */
    private void indexAppointment( boolean bHistory, int nIdAppointment )
    {
        if ( AppointmentService.findAppointmentById( nIdAppointment ) == null )
        {
            _indexingAppointmentService.deleteAppointmentAndHistory( _appointmentDataSource, _appointmentHistoryDataSource, nIdAppointment );
        }
        else
            if ( bHistory )
            {
                // the update of the state needs the document of the appointment, which may be missing too
                _indexingAppointmentService.indexAppointment( _appointmentDataSource, nIdAppointment );
                _indexingAppointmentService.indexAppointmentStateAndHistory( _appointmentDataSource, _appointmentHistoryDataSource, nIdAppointment );
            }
            else
            {
                _indexingAppointmentService.indexAppointment( _appointmentDataSource, nIdAppointment );
            }
    }
}
