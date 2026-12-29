/*
 * Copyright (c) 2002-2022, City of Paris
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
package fr.paris.lutece.plugins.elasticdata.modules.appointment.service.listener;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.function.IntFunction;

import org.apache.logging.log4j.LogManager;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Inject;

import fr.paris.lutece.plugins.appointment.business.planning.WeekDefinition;
import fr.paris.lutece.plugins.appointment.business.rule.ReservationRule;
import fr.paris.lutece.plugins.appointment.service.FormService;
import fr.paris.lutece.plugins.appointment.service.ReservationRuleService;
import fr.paris.lutece.plugins.appointment.service.event.FormEvent;
import fr.paris.lutece.plugins.appointment.service.event.SlotEndingTimeChangedEvent;
import fr.paris.lutece.plugins.appointment.service.event.SlotEvent;
import fr.paris.lutece.plugins.appointment.service.event.WeekDefinitionEvent;
import fr.paris.lutece.plugins.elasticdata.modules.appointment.service.AppointmentSlotDataSource;
import fr.paris.lutece.plugins.elasticdata.modules.appointment.service.IndexingSlotService;
import fr.paris.lutece.plugins.elasticdata.modules.appointment.service.PendingIndexActions;
import fr.paris.lutece.portal.service.event.EventAction;
import fr.paris.lutece.portal.service.event.Type;
import fr.paris.lutece.portal.service.util.RepeatedErrorLog;

/**
 * CDI event listener for appointment slot indexing in Elasticsearch
 */
@ApplicationScoped
public class AppointmentSlotServiceListener
{
    private static final RepeatedErrorLog REPEATED_ERRORS = new RepeatedErrorLog( LogManager.getLogger( ) );
    private static final String KEY_RULE = "appointment.elastic.rule";

    @Inject
    private AppointmentSlotDataSource _appointmentSlotDataSource;

    /**
     * Handle week definition list changed event
     *
     * @param event
     *            the week definition event
     */
    public void onListWeeksChanged( @ObservesAsync @Type( EventAction.UPDATE ) WeekDefinitionEvent event )
    {
        List<WeekDefinition> listWeek = event.getListWeekDefinition( );
        if ( listWeek != null && !listWeek.isEmpty( ) )
        {
            WeekDefinition weekWithDateMin = listWeek.stream( ).min( Comparator.comparing( WeekDefinition::getDateOfApply ) ).orElse( null );
            WeekDefinition weekWithDateMax = listWeek.stream( ).max( Comparator.comparing( WeekDefinition::getEndingDateOfApply ) ).orElse( null );

            indexRange( event.getIdForm( ), weekWithDateMin.getDateOfApply( ), weekWithDateMax.getEndingDateOfApply( ) );
        }
    }

    /**
     * Handle week definition assigned event
     *
     * @param event
     *            the week definition event
     */
    public void onWeekAssigned( @ObservesAsync @Type( EventAction.CREATE ) WeekDefinitionEvent event )
    {
        indexWeek( event );
    }

    /**
     * Handle week definition unassigned event
     *
     * @param event
     *            the week definition event
     */
    public void onWeekUnassigned( @ObservesAsync @Type( EventAction.REMOVE ) WeekDefinitionEvent event )
    {
        indexWeek( event );
    }

    /**
     * Handle slot changed event
     *
     * @param event
     *            the slot event
     */
    public void onSlotChanged( @ObservesAsync @Type( EventAction.UPDATE ) SlotEvent event )
    {
        PendingIndexActions.recordAndIndex( ( ) -> IndexingSlotService.indexSlot( event.getIdSlot( ), _appointmentSlotDataSource ),
                PendingIndexActions.key( PendingIndexActions.SLOT, event.getIdSlot( ) ) );
    }

    /**
     * Handle slot created event
     *
     * @param event
     *            the slot event
     */
    public void onSlotCreated( @ObservesAsync @Type( EventAction.CREATE ) SlotEvent event )
    {
        PendingIndexActions.recordAndIndex( ( ) -> IndexingSlotService.indexSlot( event.getIdSlot( ), _appointmentSlotDataSource ),
                PendingIndexActions.key( PendingIndexActions.SLOT, event.getIdSlot( ) ) );
    }

    /**
     * Handle slot removed event
     *
     * @param event
     *            the slot event
     */
    public void onSlotRemoved( @ObservesAsync @Type( EventAction.REMOVE ) SlotEvent event )
    {
        if ( event.getSlot( ) != null )
        {
            indexRange( event.getSlot( ).getIdForm( ), event.getSlot( ).getEndingDateTime( ).toLocalDate( ),
                    event.getSlot( ).getEndingDateTime( ).toLocalDate( ) );
        }
    }

    /**
     * Handle slot ending time changed event
     *
     * @param event
     *            the slot ending time changed event
     */
    public void onSlotEndingTimeChanged( @ObservesAsync SlotEndingTimeChangedEvent event )
    {
        indexRange( event.getIdForm( ), event.getEndingDateTime( ).toLocalDate( ), event.getEndingDateTime( ).toLocalDate( ) );
    }

    /**
     * Handle form changed event
     *
     * @param event
     *            the form event
     */
    public void onFormChanged( @ObservesAsync @Type( EventAction.UPDATE ) FormEvent event )
    {
        PendingIndexActions.recordAndIndex(
                ( ) -> IndexingSlotService.indexForm( _appointmentSlotDataSource, FormService.buildAppointmentFormWithoutReservationRule( event.getIdForm( ) ) ),
                PendingIndexActions.key( PendingIndexActions.FORM, event.getIdForm( ) ) );
    }

    /**
     * Handle form created event
     *
     * @param event
     *            the form event
     */
    public void onFormCreated( @ObservesAsync @Type( EventAction.CREATE ) FormEvent event )
    {
        PendingIndexActions.recordAndIndex(
                ( ) -> IndexingSlotService.indexForm( _appointmentSlotDataSource, FormService.buildAppointmentFormWithoutReservationRule( event.getIdForm( ) ) ),
                PendingIndexActions.key( PendingIndexActions.FORM, event.getIdForm( ) ) );
    }

    /**
     * Handle form removed event
     *
     * @param event
     *            the form event
     */
    public void onFormRemoved( @ObservesAsync @Type( EventAction.REMOVE ) FormEvent event )
    {
        PendingIndexActions.recordAndIndex( ( ) -> IndexingSlotService.deleteSlotsForm( _appointmentSlotDataSource, event.getIdForm( ) ),
                PendingIndexActions.key( PendingIndexActions.FORM, event.getIdForm( ) ) );
    }

    /**
     * Index the slots of the period of a week definition assigned or unassigned
     *
     * @param event
     *            the week definition event
     */
    private void indexWeek( WeekDefinitionEvent event )
    {
        int nIdForm = getIdForm( event, ReservationRuleService::findReservationRuleById );
        if ( nIdForm != 0 )
        {
            indexRange( nIdForm, event.getWeekDefinition( ).getDateOfApply( ), event.getWeekDefinition( ).getEndingDateOfApply( ) );
        }
    }

    /**
     * Get the form of a week definition event: the one of the event, or else the one of the reservation rule
     *
     * @param event
     *            the week definition event
     * @param findRule
     *            finds a reservation rule from its id
     * @return the form id, 0 if it is unknown
     */
    static int getIdForm( WeekDefinitionEvent event, IntFunction<ReservationRule> findRule )
    {
        if ( event.getIdForm( ) != 0 )
        {
            return event.getIdForm( );
        }
        int nIdRule = event.getWeekDefinition( ).getIdReservationRule( );
        ReservationRule rule = findRule.apply( nIdRule );
        if ( rule == null )
        {
            REPEATED_ERRORS.warnWithoutException( KEY_RULE, "Reservation rule " + nIdRule + " not found: the Elasticsearch index of the slots is not updated"
                    + " for the week definition from " + event.getWeekDefinition( ).getDateOfApply( ) + " to " + event.getWeekDefinition( ).getEndingDateOfApply( ) );
            return 0;
        }
        return rule.getIdForm( );
    }

    /**
     * Index the slots of a form between two dates
     *
     * @param nIdForm
     *            the form id
     * @param startingDate
     *            the first date
     * @param endingDate
     *            the last date
     */
    private void indexRange( int nIdForm, LocalDate startingDate, LocalDate endingDate )
    {
        PendingIndexActions.recordAndIndex(
                ( ) -> IndexingSlotService.indexFormByDateRange( _appointmentSlotDataSource, FormService.buildAppointmentFormWithoutReservationRule( nIdForm ),
                        startingDate, endingDate ),
                PendingIndexActions.key( PendingIndexActions.RANGE, nIdForm, startingDate, endingDate ) );
    }
}
