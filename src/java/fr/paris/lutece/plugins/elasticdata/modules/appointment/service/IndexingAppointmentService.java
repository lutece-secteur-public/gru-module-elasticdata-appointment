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
package fr.paris.lutece.plugins.elasticdata.modules.appointment.service;

import fr.paris.lutece.plugins.elasticdata.modules.appointment.service.AppointmentIndexLog.Operation;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import fr.paris.lutece.plugins.appointment.business.appointment.Appointment;
import fr.paris.lutece.plugins.appointment.business.category.Category;
import fr.paris.lutece.plugins.appointment.business.category.CategoryHome;
import fr.paris.lutece.plugins.appointment.business.form.Form;
import fr.paris.lutece.plugins.appointment.service.AppointmentService;
import fr.paris.lutece.plugins.appointment.service.AppointmentUtilities;
import fr.paris.lutece.plugins.appointment.service.FormService;
import fr.paris.lutece.plugins.appointment.service.SlotService;
import fr.paris.lutece.plugins.appointment.web.dto.AppointmentFilterDTO;
import fr.paris.lutece.plugins.appointment.web.dto.AppointmentFormDTO;
import fr.paris.lutece.plugins.elasticdata.business.DataObject;
import fr.paris.lutece.plugins.elasticdata.modules.appointment.business.AppointmentDataObject;
import fr.paris.lutece.plugins.elasticdata.modules.appointment.business.AppointmentForm;
import fr.paris.lutece.plugins.elasticdata.modules.appointment.business.AppointmentHistoryDataObject;
import fr.paris.lutece.plugins.elasticdata.modules.appointment.business.AppointmentPartialDataObject;
import fr.paris.lutece.plugins.elasticdata.service.DataSourceService;
import fr.paris.lutece.plugins.libraryelastic.util.ElasticClientException;
import fr.paris.lutece.util.httpaccess.InvalidResponseStatus;
import fr.paris.lutece.plugins.workflowcore.business.resource.ResourceHistory;
import fr.paris.lutece.plugins.workflowcore.business.resource.ResourceHistoryFilter;
import fr.paris.lutece.plugins.workflowcore.business.state.State;
import fr.paris.lutece.plugins.workflowcore.business.state.StateFilter;
import fr.paris.lutece.plugins.workflowcore.service.resource.IResourceHistoryService;
import fr.paris.lutece.plugins.workflowcore.service.resource.IResourceWorkflowService;
import fr.paris.lutece.plugins.workflowcore.service.state.IStateService;
import fr.paris.lutece.util.ReferenceItem;

@ApplicationScoped
public class IndexingAppointmentService
{

    @Inject
    private IResourceHistoryService _resourceHistoryService;
    @Inject
    private IStateService _stateService;
    @Inject
    private IResourceWorkflowService _resourceWorkflowService;

    private static AtomicBoolean _bIndexAppointmentIsRunning = new AtomicBoolean( false );
    private static AtomicBoolean _bIndexHistoryIsRunning = new AtomicBoolean( false );
    private static Queue<Integer> _queueAppointmentToIndex = new ConcurrentLinkedQueue<>( );
    private static Queue<Integer> _queueAppointmentHistoryToIndex = new ConcurrentLinkedQueue<>( );
    private static Queue<Integer> _queueAppointmentHistoryToDelete = new ConcurrentLinkedQueue<>( );
    private static final int HISTORY_DELETION_ATTEMPTS = 2;
    private static final String RESULT_NOT_FOUND = "\"result\":\"not_found\"";
    private static final Logger LOGGER = LogManager.getLogger( );

    private static final int _nBatchSize = 100;

    /**
     * index appointmentpartial data object and history data object
     *
     * @param appointmentDataSource
     *            the appointment DataSource
     * @param appointmentHistoryDataSource
     *            the appointment history DataSource
     * @param nIdAppointment
     *            the id of appointment to index
     */
    public void indexAppointmentStateAndHistory( AppointmentDataSource appointmentDataSource, AppointmentHistoryDataSource appointmentHistoryDataSource,
            int nIdAppointment )
    {
        if ( _bIndexHistoryIsRunning.compareAndSet( false, true ) )
        {
            Integer nIdresource = nIdAppointment;
            try
            {
                do
                {
                    indexingAppointmentStateAndHistory( appointmentDataSource, appointmentHistoryDataSource, nIdresource );
                    AppointmentIndexLog.answered( Operation.HISTORY_WRITE );
                    nIdresource = _queueAppointmentHistoryToIndex.poll( );
                }
                while ( nIdresource != null );
            }
            catch( ElasticClientException e )
            {
                AppointmentIndexLog.failed( Operation.HISTORY_WRITE, "state and history of the appointment " + nIdresource, e );
            }
            finally
            {
                // the removals of appointments received during this indexing are applied after its writes
                deletePendingHistories( appointmentHistoryDataSource );
                _bIndexHistoryIsRunning.set( false );
                processHistoryDeletions( appointmentHistoryDataSource );
                if ( AppointmentIndexLog.isPaused( ) )
                {
                    // the updates stay in the table : each one would wait for its timeout here
                    _queueAppointmentHistoryToIndex.clear( );
                }
                if ( !_queueAppointmentHistoryToIndex.isEmpty( ) )
                {
                    indexAppointmentStateAndHistory( appointmentDataSource, appointmentHistoryDataSource, _queueAppointmentHistoryToIndex.poll( ) );
                }
            }
        }
        else
            if ( !_queueAppointmentHistoryToIndex.contains( nIdAppointment ) )
            {
                _queueAppointmentHistoryToIndex.add( nIdAppointment );
            }
    }

    /**
     * Index appointment data object
     *
     * @param appointmentDataSource
     *            the appointment Datasource
     * @param nIdAppointment
     *            the id of appointment to index
     */
    public void indexAppointment( AppointmentDataSource appointmentDataSource, int nIdAppointment )
    {
        if ( _bIndexAppointmentIsRunning.compareAndSet( false, true ) )
        {
            Integer nIdresource = nIdAppointment;
            try
            {
                do
                {
                    indexingAppointment( appointmentDataSource, nIdresource );
                    AppointmentIndexLog.answered( Operation.APPOINTMENT_WRITE );
                    nIdresource = _queueAppointmentToIndex.poll( );
                }
                while ( nIdresource != null );
            }
            catch( ElasticClientException e )
            {
                AppointmentIndexLog.failed( Operation.APPOINTMENT_WRITE, "appointment " + nIdresource, e );
            }
            finally
            {
                _bIndexAppointmentIsRunning.set( false );
                if ( AppointmentIndexLog.isPaused( ) )
                {
                    // the updates stay in the table : each one would wait for its timeout here
                    _queueAppointmentToIndex.clear( );
                }
                if ( !_queueAppointmentToIndex.isEmpty( ) )
                {
                    indexAppointment( appointmentDataSource, _queueAppointmentToIndex.poll( ) );
                }
            }
        }
        else
            if ( !_queueAppointmentToIndex.contains( nIdAppointment ) )
            {
                _queueAppointmentToIndex.add( nIdAppointment );
            }
    }

    /**
     * Delete appointment in the index and his workflow history.
     * The history documents are deleted under the same guard as the indexing of the histories: when that indexing is running (it may be
     * writing the history of this very appointment, which puts a delete by query in version conflict and would put the documents back after
     * it), the deletion is queued and applied once its writes are done.
     *
     * @param appointmentDataSource
     *            the appointment DataSource
     * @param appointmentHistoryDataSource
     *            the appointment history DataSource
     * @param nIdAppointment
     *            the appointment id to remove in the index
     */
    public void deleteAppointmentAndHistory( AppointmentDataSource appointmentDataSource, AppointmentHistoryDataSource appointmentHistoryDataSource,
            int nIdAppointment )
    {
        try
        {
            Map<String, Integer> mapVersions = PendingIndexActions.beginVersions( PendingIndexActions.APPOINTMENT, List.of( nIdAppointment ) );
            deleteAppointmentDocument( appointmentDataSource, nIdAppointment );
            PendingIndexActions.doneVersions( mapVersions );
            AppointmentIndexLog.answered( Operation.APPOINTMENT_REMOVAL );
        }
        catch( ElasticClientException e )
        {
            AppointmentIndexLog.removalFailed( Operation.APPOINTMENT_REMOVAL, "appointment " + nIdAppointment, e );
        }
        // a removed appointment is no longer reindexed
        _queueAppointmentHistoryToIndex.remove( nIdAppointment );
        if ( !_queueAppointmentHistoryToDelete.contains( nIdAppointment ) )
        {
            _queueAppointmentHistoryToDelete.add( nIdAppointment );
        }
        processHistoryDeletions( appointmentHistoryDataSource );
    }

    /**
     * Apply the pending deletions of histories now if no indexing of the histories is running; otherwise the running indexing applies them when
     * its writes are done
     *
     * @param appointmentHistoryDataSource
     *            the appointment history DataSource
     */
    private void processHistoryDeletions( AppointmentHistoryDataSource appointmentHistoryDataSource )
    {
        if ( !_queueAppointmentHistoryToDelete.isEmpty( ) && _bIndexHistoryIsRunning.compareAndSet( false, true ) )
        {
            try
            {
                deletePendingHistories( appointmentHistoryDataSource );
            }
            finally
            {
                _bIndexHistoryIsRunning.set( false );
            }
        }
    }

    /**
     * Delete the history documents of the appointments removed meanwhile. Must be called while holding the guard of the indexing of the histories.
     * A deletion still in version conflict is tried again once.
     *
     * @param appointmentHistoryDataSource
     *            the appointment history DataSource
     */
    private void deletePendingHistories( AppointmentHistoryDataSource appointmentHistoryDataSource )
    {
        if ( AppointmentIndexLog.isPaused( ) )
        {
            // the call before this one met an outage : the removals stay in the table, the first one would wait for its timeout here
            _queueAppointmentHistoryToDelete.clear( );
            return;
        }
        Integer nIdAppointment = _queueAppointmentHistoryToDelete.poll( );
        while ( nIdAppointment != null )
        {
            for ( int nAttempt = 1; nAttempt <= HISTORY_DELETION_ATTEMPTS; nAttempt++ )
            {
                try
                {
                    Map<String, Integer> mapVersions = PendingIndexActions.beginVersions( PendingIndexActions.HISTORY, List.of( nIdAppointment ) );
                    deleteHistoryDocuments( appointmentHistoryDataSource, nIdAppointment );
                    PendingIndexActions.doneVersions( mapVersions );
                    AppointmentIndexLog.answered( Operation.HISTORY_REMOVAL );
                    break;
                }
                catch( ElasticClientException e )
                {
                    boolean bOutage = AppointmentIndexLog.isOutage( e );
                    if ( bOutage || nAttempt == HISTORY_DELETION_ATTEMPTS )
                    {
                        AppointmentIndexLog.removalFailed( Operation.HISTORY_REMOVAL, "history of the appointment " + nIdAppointment, e );
                    }
                    if ( bOutage )
                    {
                        // the removals stay in the table : each one would wait for its timeout here
                        _queueAppointmentHistoryToDelete.clear( );
                        return;
                    }
                }
            }
            nIdAppointment = _queueAppointmentHistoryToDelete.poll( );
        }
    }

    /**
     * Delete the document of an appointment in the index
     *
     * @param appointmentDataSource
     *            the appointment DataSource
     * @param nIdAppointment
     *            the appointment id
     * @throws ElasticClientException
     *             if Elastic reports an error
     */
    void deleteAppointmentDocument( AppointmentDataSource appointmentDataSource, int nIdAppointment ) throws ElasticClientException
    {
        try
        {
            DataSourceService.deleteById( appointmentDataSource, String.valueOf( nIdAppointment ) );
        }
        catch( ElasticClientException e )
        {
            if ( !isDocumentMissing( e ) )
            {
                throw e;
            }
            LOGGER.debug( "The appointment {} is not in the index, there is nothing to remove", nIdAppointment );
        }
    }

    /**
     * Tells whether Elasticsearch answered that the document to remove does not exist, for instance because its creation was missed during an outage. Another
     * 404 (wrong URL) stays an error.
     *
     * @param e
     *            the failure of the removal
     * @return true if the document does not exist
     */
    static boolean isDocumentMissing( ElasticClientException e )
    {
        InvalidResponseStatus refusal = ExceptionUtils.throwableOfType( e, InvalidResponseStatus.class );
        return refusal != null && refusal.getResponseStatus( ) == 404 && refusal.getResponseBody( ) != null
                && refusal.getResponseBody( ).replace( " ", "" ).contains( RESULT_NOT_FOUND );
    }

    /**
     * Delete the workflow history documents of an appointment in the index
     *
     * @param appointmentHistoryDataSource
     *            the appointment history DataSource
     * @param nIdAppointment
     *            the appointment id
     * @throws ElasticClientException
     *             if Elastic reports an error
     */
    void deleteHistoryDocuments( AppointmentHistoryDataSource appointmentHistoryDataSource, int nIdAppointment ) throws ElasticClientException
    {
        DataSourceService.deleteByQuery( appointmentHistoryDataSource, AppointmentSlotUtil.buildQueryIdResource( nIdAppointment ) );
    }

    /**
     * build data object to indexing
     *
     * @param listIdDataObject
     *            the list of data object
     * @return the list of data object
     */
    public List<DataObject> buildDataObjects( List<Integer> listIdDataObject )
    {

        Integer nIdstate;
        List<DataObject> collResult = new ArrayList<>( );
        Map<Integer, AppointmentForm> mapForm = new HashMap<>( );
        AppointmentFilterDTO filter = new AppointmentFilterDTO( );
        filter.setListIdAppointment( listIdDataObject );
        Map<Integer, State> mapState = _stateService.getListStateByFilter( new StateFilter( ) ).stream( )
                .collect( Collectors.toMap( State::getId, state -> state ) );
        Map<Integer, Category> mapCategory = CategoryHome.findAllCategories( ).stream( ).collect( Collectors.toMap( Category::getIdCategory, cat -> cat ) );
        Map<Integer, Integer> mapIdState = new HashMap<>( );

        for ( ReferenceItem ref : FormService.findAllInReferenceList( ) )
        {
            AppointmentFormDTO appointmentFormDTO = FormService.buildAppointmentFormWithoutReservationRule( Integer.parseInt( ref.getCode( ) ) );
            mapForm.put( appointmentFormDTO.getIdForm( ), new AppointmentForm( appointmentFormDTO, mapCategory.get( appointmentFormDTO.getIdCategory( ) ) ) );
            mapIdState.putAll( _resourceWorkflowService.getListIdStateByListId( listIdDataObject, appointmentFormDTO.getIdWorkflow( ),
                    Appointment.APPOINTMENT_RESOURCE_TYPE, appointmentFormDTO.getIdForm( ) ) );
        }
        List<Appointment> listAppointment = AppointmentService.findListAppointmentsByFilter( filter );
        if ( !CollectionUtils.isEmpty( listAppointment ) )
        {
            for ( Appointment appointment : listAppointment )
            {

                nIdstate = mapIdState.get( appointment.getIdAppointment( ) );
                AppointmentDataObject apptDataObject = new AppointmentDataObject( appointment, ( nIdstate != null ) ? mapState.get( nIdstate ) : null,
                        mapForm.get( appointment.getSlot( ).get( 0 ).getIdForm( ) ) );
                collResult.add( apptDataObject );
            }
        }
        return collResult;
    }

    /**
     * Build history workflow data objects
     *
     * @param listIdDataObjects
     *            the list id resources/appointment
     * @return list DataObject
     */
    public List<DataObject> buildHistoryWfDataObjects( List<Integer> listIdDataObjects )
    {

        ResourceHistoryFilter filter = new ResourceHistoryFilter( );
        filter.setListIdResources( listIdDataObjects );
        filter.setResourceType( Appointment.APPOINTMENT_RESOURCE_TYPE );
        List<DataObject> listResourceHistoryDataObject = new ArrayList<>( );
        List<ResourceHistory> listFormResourceHistory = _resourceHistoryService.getAllHistoryByFilter( filter );
        listResourceHistoryDataObject.addAll( getResourceHistoryListDataObject( listFormResourceHistory ) );

        return listResourceHistoryDataObject;
    }

    /**
     * index appointmentpartial data object and history data object
     *
     * @param appointmentDataSource
     *            the appointment DataSource
     * @param appointmentHistoryDataSource
     *            the appointment history DataSource
     * @param nIdAppointment
     *            the id of appointment to index
     * @throws ElasticClientException
     *             the Exception
     */
    void indexingAppointmentStateAndHistory( AppointmentDataSource appointmentDataSource, AppointmentHistoryDataSource appointmentHistoryDataSource,
            int nIdresource ) throws ElasticClientException
    {
        if ( _queueAppointmentHistoryToIndex.isEmpty( ) || _queueAppointmentHistoryToIndex.size( ) < _nBatchSize )
        {
            Map<String, Integer> mapVersions = PendingIndexActions.beginVersions( PendingIndexActions.HISTORY, List.of( nIdresource ) );
            Appointment appt = AppointmentService.findAppointmentById( nIdresource );
            appt.setSlot( SlotService.findListSlotByIdAppointment( appt.getIdAppointment( ) ) );
            Form form = FormService.findFormLightByPrimaryKey( appt.getSlot( ).get( 0 ).getIdForm( ) );
            AppointmentPartialDataObject appPartialData = new AppointmentPartialDataObject( nIdresource,
                    _stateService.findByResource( nIdresource, Appointment.APPOINTMENT_RESOURCE_TYPE, form.getIdWorkflow( ) ), appt.getIsCancelled( ) );

            DataSourceService.partialUpdate( appointmentDataSource, appPartialData.getId( ), appPartialData );
            DataSourceService.processIncrementalIndexing( new StringBuilder( ), appointmentHistoryDataSource,
                    getResourceHistoryDataObject( nIdresource, appt, form ) );
            PendingIndexActions.doneVersions( mapVersions );
        }
        else
        {
            indexListAppointmentAndHistory( appointmentDataSource, appointmentHistoryDataSource, _queueAppointmentHistoryToIndex, nIdresource );
        }
    }

    /**
     * Index appointment data object
     *
     * @param appointmentDataSource
     *            the appointment Datasource
     * @param nIdAppointment
     *            the id of appointment to index
     * @throws ElasticClientException
     *             the Exception
     */
    private void indexingAppointment( AppointmentDataSource appointmentDataSource, int nIdresource ) throws ElasticClientException
    {
        if ( _queueAppointmentToIndex.isEmpty( ) || _queueAppointmentToIndex.size( ) < _nBatchSize )
        {
            Map<String, Integer> mapVersions = PendingIndexActions.beginVersions( PendingIndexActions.APPOINTMENT, List.of( nIdresource ) );
            DataSourceService.processIncrementalIndexing( appointmentDataSource, builAppointmentDataObject( nIdresource ) );
            PendingIndexActions.doneVersions( mapVersions );
        }
        else
        {
            indexListAppointment( appointmentDataSource, _queueAppointmentToIndex, nIdresource );
        }
    }

    /**
     * build list of AppointmentHistoryDataObject object
     *
     * @param listResourceHistory
     *            the resource workflow history
     *
     * @return The list of AppointmentHistoryDataObject object
     */
    private List<AppointmentHistoryDataObject> getResourceHistoryListDataObject( List<ResourceHistory> listResourceHistory )
    {
        List<AppointmentHistoryDataObject> appointmentHistoryList = new ArrayList<>( );
        if ( CollectionUtils.isNotEmpty( listResourceHistory ) )
        {
            Map<Integer, AppointmentForm> listAppointmentForm = getAllAppointmentForms( );
            Map<Integer, List<ResourceHistory>> resourceHistoryByResource = listResourceHistory.stream( )
                    .collect( Collectors.groupingBy( ResourceHistory::getIdResource ) );
            AppointmentFilterDTO filter = new AppointmentFilterDTO( );
            filter.setListIdAppointment( new ArrayList<Integer>( resourceHistoryByResource.keySet( ) ) );
            List<Appointment> listAppointment = AppointmentService.findListAppointmentsByFilter( filter );

            AppointmentForm appointmentForm;
            Timestamp appointmentCreation;
            Timestamp appointmentPreviousActionCreation;
            Timestamp appointmentDate;
            if ( !CollectionUtils.isEmpty( listAppointment ) )
            {
                for ( Appointment appointment : listAppointment )
                {

                    List<ResourceHistory> listResourceHistorySorted = sortHistory(
                            resourceHistoryByResource.get( appointment.getIdAppointment( ) ) );
                    appointmentCreation = appointment.getAppointmentTakenSqlDate( );
                    appointmentPreviousActionCreation = appointmentCreation;
                    appointmentDate = Timestamp.valueOf( AppointmentUtilities.getStartingDateTime( appointment ) );
                    for ( ResourceHistory resourceHistory : listResourceHistorySorted )
                    {
                        appointmentForm = listAppointmentForm.get( appointment.getSlot( ).get( 0 ).getIdForm( ) );
                        AppointmentHistoryDataObject appointmentHistoryDataObject = new AppointmentHistoryDataObject( resourceHistory.getId( ),
                                appointmentForm );
                        appointmentHistoryDataObject.setAppointmentId( AppointmentSlotUtil.INSTANCE_NAME + "_" + resourceHistory.getIdResource( ) );
                        appointmentHistoryDataObject.setTimestamp( resourceHistory.getCreationDate( ).getTime( ) );
                        appointmentHistoryDataObject.setTaskDuration( duration( appointmentPreviousActionCreation, resourceHistory.getCreationDate( ) ) );
                        appointmentHistoryDataObject.setAppointmentDuration( duration( appointmentCreation, resourceHistory.getCreationDate( ) ) );
                        appointmentHistoryDataObject.setAppointmentDateActionDateDuration( duration( resourceHistory.getCreationDate( ), appointmentDate ) );
                        appointmentHistoryDataObject.setActionName( resourceHistory.getAction( ).getName( ) );
                        appointmentHistoryDataObject.setCreationDate( resourceHistory.getCreationDate( ) );

                        appointmentPreviousActionCreation = resourceHistory.getCreationDate( );

                        appointmentHistoryList.add( appointmentHistoryDataObject );
                    }
                }
            }
        }
        return appointmentHistoryList;
    }

    /**
     * return The duration in milli
     *
     * @param start
     *            The start time.
     * @param end
     *            The end time.
     * @return The duration in milli
     */
    private long duration( java.sql.Timestamp start, java.sql.Timestamp end )
    {
        return end.getTime( ) - start.getTime( );
    }

    /**
     * Index list of appointment
     *
     * @param queueApptToIndex
     *            the Queue of id appointment
     * @param nIdAppointment
     *            the id appointment
     * @throws ElasticClientException
     *             the Exception
     */
    private void indexListAppointment( AppointmentDataSource appointmentDataSource, Queue<Integer> queueApptToIndex, int nIdAppointment )
            throws ElasticClientException
    {

        StringBuilder builder = new StringBuilder( );
        List<Integer> listIdappointment = new ArrayList<>( );
        if ( !queueApptToIndex.contains( nIdAppointment ) )
            queueApptToIndex.add( nIdAppointment );
        while ( !queueApptToIndex.isEmpty( ) && listIdappointment.size( ) <= _nBatchSize )
        {

            listIdappointment.add( queueApptToIndex.poll( ) );
        }
        Map<String, Integer> mapVersions = PendingIndexActions.beginVersions( PendingIndexActions.APPOINTMENT, listIdappointment );
        DataSourceService.processIncrementalIndexing( builder, appointmentDataSource, buildDataObjects( listIdappointment ) );
        PendingIndexActions.doneVersions( mapVersions );
        LOGGER.debug( builder );
    }

    /**
     * Build appointment data object
     *
     * @param nIdAppointment
     *            the appointment id
     */
    private AppointmentDataObject builAppointmentDataObject( int nIdAppointment )
    {
        Appointment appointment = AppointmentService.findAppointmentById( nIdAppointment );
        appointment.setSlot( SlotService.findListSlotByIdAppointment( appointment.getIdAppointment( ) ) );
        AppointmentFormDTO form = FormService.buildAppointmentFormWithoutReservationRule( appointment.getSlot( ).get( 0 ).getIdForm( ) );
        Category category = ( form.getIdCategory( ) != 0 ) ? CategoryHome.findByPrimaryKey( form.getIdCategory( ) ) : null;
        return new AppointmentDataObject( appointment, AppointmentSlotUtil.getState( appointment.getIdAppointment( ), form.getIdWorkflow( ) ),
                new AppointmentForm( form, category ) );
    }

    /**
     * Sort the history of a resource from the first action to the last one. The date has a precision of one second: the id gives the order of
     * the actions done in the same second.
     *
     * @param listResourceHistory
     *            the history, in any order
     * @return the sorted history
     */
    static List<ResourceHistory> sortHistory( Collection<ResourceHistory> listResourceHistory )
    {
        return listResourceHistory.stream( ).sorted( Comparator.comparing( ResourceHistory::getCreationDate ).thenComparingInt( ResourceHistory::getId ) )
                .collect( Collectors.toList( ) );
    }

    /**
     * build AppointmentHistoryDataObject objects
     *
     * @param nIdresource
     *            the id resource
     * @param appt
     *            the appointment obect
     * @return return an AppointmentHistoryDataObject object
     */
    private List<DataObject> getResourceHistoryDataObject( int nIdresource, Appointment appt, Form form )
    {
        List<DataObject> appointmentHistoryList = new ArrayList<>( );
        ResourceHistoryFilter filter = new ResourceHistoryFilter( );
        filter.setListIdResources( Arrays.asList( nIdresource ) );
        filter.setResourceType( Appointment.APPOINTMENT_RESOURCE_TYPE );
        filter.setIdWorkflow( form.getIdWorkflow( ) );
        List<ResourceHistory> listResourceHistory = sortHistory( _resourceHistoryService.getAllHistoryByFilter( filter ) );
        Timestamp appointmentPreviousActionCreation = appt.getAppointmentTakenSqlDate( );
        Timestamp appointmentDate = Timestamp.valueOf( AppointmentUtilities.getStartingDateTime( appt ) );
        for ( ResourceHistory resourceHistory : listResourceHistory )
        {

            AppointmentHistoryDataObject appointmentHistoryDataObject = new AppointmentHistoryDataObject( resourceHistory.getId( ),
                    getAppointmentForm( form.getIdForm( ) ) );
            appointmentHistoryDataObject.setAppointmentId( AppointmentSlotUtil.INSTANCE_NAME + "_" + resourceHistory.getIdResource( ) );
            appointmentHistoryDataObject.setTimestamp( resourceHistory.getCreationDate( ).getTime( ) );
            appointmentHistoryDataObject.setTaskDuration( duration( appointmentPreviousActionCreation, resourceHistory.getCreationDate( ) ) );
            appointmentHistoryDataObject.setAppointmentDuration( duration( appt.getAppointmentTakenSqlDate( ), resourceHistory.getCreationDate( ) ) );
            appointmentHistoryDataObject.setAppointmentDateActionDateDuration( duration( resourceHistory.getCreationDate( ), appointmentDate ) );
            appointmentHistoryDataObject.setActionName( resourceHistory.getAction( ).getName( ) );
            appointmentHistoryDataObject.setCreationDate( resourceHistory.getCreationDate( ) );

            appointmentPreviousActionCreation = resourceHistory.getCreationDate( );

            appointmentHistoryList.add( appointmentHistoryDataObject );
        }
        return appointmentHistoryList;
    }

    /**
     * Index list appointment and their history workflow
     *
     * @param appointmentDataSource
     *            the appointment DataSource
     * @param appointmentHistoryDataSource
     *            the appointment history DataSource
     * @param queueAppointmentHistoryToIndex
     *            the queue
     * @param nIdAppointment
     *            the id of appointment to index
     * @throws ElasticClientException
     *             the ElasticClientException
     */
    private void indexListAppointmentAndHistory( AppointmentDataSource appointmentDataSource, AppointmentHistoryDataSource appointmentHistoryDataSource,
            Queue<Integer> queueAppointmentHistoryToIndex, int nIdAppointment ) throws ElasticClientException
    {

        StringBuilder builder = new StringBuilder( );
        List<Integer> listIdappointment = new ArrayList<>( );
        queueAppointmentHistoryToIndex.add( nIdAppointment );

        while ( !queueAppointmentHistoryToIndex.isEmpty( ) && listIdappointment.size( ) <= _nBatchSize )
        {

            listIdappointment.add( queueAppointmentHistoryToIndex.poll( ) );

        }
        Map<String, Integer> mapVersions = PendingIndexActions.beginVersions( PendingIndexActions.HISTORY, listIdappointment );
        DataSourceService.processIncrementalIndexing( builder, appointmentDataSource, buildDataObjects( listIdappointment ) );
        DataSourceService.processIncrementalIndexing( builder, appointmentHistoryDataSource, buildHistoryWfDataObjects( listIdappointment ) );
        PendingIndexActions.doneVersions( mapVersions );
        LOGGER.debug( builder );
    }

    /**
     * Get appointment form
     *
     * @param idForm
     *            the form id
     * @return the appointment form
     */
    private AppointmentForm getAppointmentForm( int idForm )
    {

        AppointmentFormDTO formDTO = FormService.buildAppointmentFormWithoutReservationRule( idForm );
        Category category = ( formDTO.getIdCategory( ) != 0 ) ? CategoryHome.findByPrimaryKey( formDTO.getIdCategory( ) ) : null;
        return new AppointmentForm( formDTO, category );
    }

    /**
     * Get all appointment forms mapped with form id
     *
     * @return the map with form id and appointment form
     */
    private Map<Integer, AppointmentForm> getAllAppointmentForms( )
    {
        Map<Integer, AppointmentForm> listAppointmentForm = new HashMap<>( );

        for ( Form form : FormService.findAllForms( ) )
        {

            listAppointmentForm.put( form.getIdForm( ), getAppointmentForm( form.getIdForm( ) ) );
        }
        return listAppointmentForm;
    }
}
