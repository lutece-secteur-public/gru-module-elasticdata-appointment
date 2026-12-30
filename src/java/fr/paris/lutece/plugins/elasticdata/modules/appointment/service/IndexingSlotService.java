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
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntPredicate;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import fr.paris.lutece.plugins.appointment.business.category.Category;
import fr.paris.lutece.plugins.appointment.business.category.CategoryHome;
import fr.paris.lutece.plugins.appointment.business.slot.Slot;
import fr.paris.lutece.plugins.appointment.service.FormService;
import fr.paris.lutece.plugins.appointment.service.SlotService;
import fr.paris.lutece.plugins.appointment.service.WeekDefinitionService;
import fr.paris.lutece.plugins.appointment.web.dto.AppointmentFormDTO;
import fr.paris.lutece.plugins.elasticdata.business.DataObject;
import fr.paris.lutece.plugins.elasticdata.business.DataSource;
import fr.paris.lutece.plugins.elasticdata.modules.appointment.business.AppointmentSlotDataObject;
import fr.paris.lutece.plugins.elasticdata.service.DataSourceService;
import fr.paris.lutece.plugins.libraryelastic.util.ElasticClientException;
import fr.paris.lutece.portal.service.util.RepeatedErrorLog;

public class IndexingSlotService
{

    private static final Logger LOGGER = LogManager.getLogger( );
    static final int _nBatchSize = 100;
    private static ConcurrentMap<Integer, AtomicBoolean> _lockIndexerIsRuning = new ConcurrentHashMap<>( );
    private static ConcurrentMap<Integer, AtomicBoolean> _lockIndexToLunch = new ConcurrentHashMap<>( );
    private static AtomicBoolean _bIndexIsRunning = new AtomicBoolean( false );
    /** the daemon found the lock of the slots taken : it is woken up when the lock is released */
    private static AtomicBoolean _bDaemonWaits = new AtomicBoolean( false );
    // the slots received while others are indexed (replaced by a test double in the unit tests)
    static Queue<Integer> _queueSlotToIndex = new ConcurrentLinkedQueue<>( );
    // writes of the slots of a form in the index (replaced by a test double in the unit tests)
    static FormSlotsIndex _formSlotsIndex = new ElasticFormSlotsIndex( );
    // forms removed while their reindexing was running: their slots are deleted when that reindexing ends
    private static Set<Integer> _setFormToDelete = ConcurrentHashMap.newKeySet( );
    private static final int FORM_DELETION_ATTEMPTS = 2;
    // tells whether a form still exists (replaced by a test double in the unit tests)
    static IntPredicate _formExists = nIdForm -> FormService.findFormLightByPrimaryKey( nIdForm ) != null;

    private IndexingSlotService( )
    {

    }

    /**
     * Index the form and the slots in elastic-searche. The form is read again at each pass, once its action is known : it may have changed since the caller read
     * it.
     * 
     * @param dataSource
     *            the data source
     * @param apptFormdto
     *            the form
     */
    public static void indexForm( DataSource dataSource, AppointmentFormDTO apptFormDTO )
    {
        if ( apptFormDTO == null )
        {
            // the form has been removed since the event
            return;
        }
        AtomicBoolean bIndexIsRunning = getIndexRuningLock( apptFormDTO.getIdForm( ) );
        AtomicBoolean bIndexToLunch = getIndexToLunchLock( apptFormDTO.getIdForm( ) );
        bIndexToLunch.set( true );
        if ( bIndexIsRunning.compareAndSet( false, true ) )
        {
            StringBuilder sbuilderLogs = new StringBuilder( );
            boolean bWakeUp = false;
            try
            {
                while ( bIndexToLunch.compareAndSet( true, false ) )
                {
                    Map<String, Integer> mapVersions = PendingIndexActions
                            .beginVersions( List.of( PendingIndexActions.key( PendingIndexActions.FORM, apptFormDTO.getIdForm( ) ) ) );
                    AppointmentFormDTO currentForm = _formSlotsIndex.readForm( apptFormDTO.getIdForm( ) );
                    if ( currentForm == null )
                    {
                        // removed meanwhile : its slots are deleted below
                        break;
                    }
                    _formSlotsIndex.reindex( dataSource, currentForm, sbuilderLogs );
                    bWakeUp = PendingIndexActions.doneReindexing( mapVersions );
                    AppointmentIndexLog.answered( Operation.SLOT_WRITE );
                }

            }
            catch( ElasticClientException e )
            {
                AppointmentIndexLog.failed( Operation.SLOT_WRITE, "slots of the form " + apptFormDTO.getIdForm( ), e );
            }
            finally
            {
                // a removal of the form received during this reindexing is applied after its writes
                deletePendingSlots( dataSource, apptFormDTO.getIdForm( ) );
                bIndexIsRunning.set( false );
                processFormDeletion( dataSource, apptFormDTO.getIdForm( ) );
                deleteSlotsOfRemovedForm( dataSource, apptFormDTO.getIdForm( ) );
            }
            wakeUp( bWakeUp );
        }

    }

    /**
     * Wake up the daemon that does the pending updates
     *
     * @param bNeeded
     *            false to do nothing
     */
    private static void wakeUp( boolean bNeeded )
    {
        if ( bNeeded )
        {
            AppointmentIndexLog._wakeUp.run( );
        }
    }

    /**
     * Delete the slots of a form that no longer exists. Called after each write of slots: the form may have been removed, here or on another
     * instance, between the reading of its slots and their writing, and its removal is then already processed.
     *
     * @param dataSource
     *            the data source
     * @param nIdForm
     *            the form id
     */
    static void deleteSlotsOfRemovedForm( DataSource dataSource, int nIdForm )
    {
        if ( !_formExists.test( nIdForm ) )
        {
            deleteSlotsForm( dataSource, nIdForm );
        }
    }

    /**
     * Index the form and the slots in elastic-searche. The form is read again once its action is known : it may have changed since the caller read it.
     * 
     * @param dataSource
     *            the data source
     * @param apptFormdto
     *            the form
     */
    public static void indexFormByDateRange( DataSource dataSource, AppointmentFormDTO apptFormDTO, LocalDate startingDate, LocalDate endingDate )
    {
        if ( apptFormDTO == null )
        {
            // the form has been removed since the event
            return;
        }
        StringBuilder sbuilderLogs = new StringBuilder( );
        boolean bWakeUp = false;
        try
        {
            Map<String, Integer> mapVersions = PendingIndexActions
                    .beginVersions( List.of( PendingIndexActions.key( PendingIndexActions.RANGE, apptFormDTO.getIdForm( ), startingDate, endingDate ) ) );
            AppointmentFormDTO currentForm = _formSlotsIndex.readForm( apptFormDTO.getIdForm( ) );
            if ( currentForm == null )
            {
                // removed meanwhile : its slots are deleted below, and the daemon removes the action
                return;
            }
            _formSlotsIndex.reindexRange( dataSource, currentForm, startingDate, endingDate, sbuilderLogs );
            bWakeUp = PendingIndexActions.doneReindexing( mapVersions );
            AppointmentIndexLog.answered( Operation.SLOT_WRITE );
        }
        catch( ElasticClientException e )
        {
            AppointmentIndexLog.failed( Operation.SLOT_WRITE, "slots of the form " + apptFormDTO.getIdForm( ) + " from " + startingDate + " to " + endingDate, e );
        }
        finally
        {
            deleteSlotsOfRemovedForm( dataSource, apptFormDTO.getIdForm( ) );
        }
        wakeUp( bWakeUp );
    }

    /**
     * Index the slot (and the related form to have the good number of available places) in elasticsearch
     * 
     * @param nIdSlot
     *            the id slot
     * @param dataSource
     *            the data source
     */
    public static void indexSlot( int nIdSlot, DataSource dataSource )
    {
        if ( _bIndexIsRunning.compareAndSet( false, true ) )
        {
            Integer nIdresource = nIdSlot;
            try
            {
                do
                {

                    indexingSlot( nIdresource, dataSource );
                    nIdresource = _queueSlotToIndex.poll( );

                }
                while ( nIdresource != null );
            }
            catch( ElasticClientException e )
            {
                AppointmentIndexLog.failed( Operation.SLOT_WRITE, "slot " + nIdresource, e );
            }
            finally
            {
                endSlotIndexing( dataSource );
            }
        }
        else
            if ( !_queueSlotToIndex.contains( nIdSlot ) )
            {
                _queueSlotToIndex.add( nIdSlot );
            }
    }

    /**
     * Index a batch of slots in one request, for the daemon : Elasticsearch and the queue are called once for all of them. When another thread indexes slots,
     * nothing is done : given to this thread, the slots would be done one by one. The daemon is woken up when this thread ends.
     *
     * @param listIdSlot
     *            the ids of the slots
     * @param dataSource
     *            the data source
     * @return false if another thread indexes slots
     * @throws ElasticClientException
     *             if the request fails : it does not tell which slot is refused. Only an outage is already logged.
     */
    static boolean indexSlots( List<Integer> listIdSlot, DataSource dataSource ) throws ElasticClientException
    {
        if ( !_bIndexIsRunning.compareAndSet( false, true ) )
        {
            _bDaemonWaits.set( true );
            // tried again : the lock may have been released before the line above
            if ( !_bIndexIsRunning.compareAndSet( false, true ) )
            {
                return false;
            }
            _bDaemonWaits.set( false );
        }
        try
        {
            indexListSlot( listIdSlot, dataSource );
            return true;
        }
        catch( ElasticClientException e )
        {
            if ( AppointmentIndexLog.isOutage( e ) )
            {
                AppointmentIndexLog.failed( Operation.SLOT_WRITE, listIdSlot.size( ) + " slot(s)", e );
            }
            throw e;
        }
        finally
        {
            endSlotIndexing( dataSource );
        }
    }

    /**
     * Release the lock of the indexing of the slots, then index the slots received meanwhile. The daemon that waits is woken up after the last one : before, it
     * would find the lock taken again.
     *
     * @param dataSource
     *            the data source
     */
    private static void endSlotIndexing( DataSource dataSource )
    {
        _bIndexIsRunning.set( false );
        boolean bPaused = AppointmentIndexLog.isPaused( );
        if ( bPaused )
        {
            // the updates stay in the table : each one would wait for its timeout here
            _queueSlotToIndex.clear( );
        }
        // null when another thread has emptied the queue
        Integer nNext = _queueSlotToIndex.poll( );
        if ( nNext != null )
        {
            indexSlot( nNext, dataSource );
        }
        else
        {
            // after an outage, the daemon is woken up by the first answer
            wakeUp( _bDaemonWaits.compareAndSet( true, false ) && !bPaused );
        }
    }

    /**
     * Index the slot (and the related form to have the good number of available places) in elasticsearch
     * 
     * @param nIdSlot
     *            the id slot
     * @param dataSource
     *            the data source
     * @throws ElasticClientException
     *             the Exception
     */
    private static void indexingSlot( int nIdresource, DataSource dataSource ) throws ElasticClientException
    {

        if ( _queueSlotToIndex.isEmpty( ) || _queueSlotToIndex.size( ) < _nBatchSize )
        {
            indexListSlot( List.of( nIdresource ), dataSource );
        }
        else
        {
            indexListSlot( _queueSlotToIndex, nIdresource, dataSource );
        }
    }

    /**
     * Delete list slot of the form in the index
     * 
     * @param dataSource
     *            the data source
     * @param nIdForm
     *            the form id
     */
    public static void deleteSlotsForm( DataSource dataSource, int nIdForm )
    {
        // the slots are deleted under the reindexing lock of the form: if a reindexing is running (it may be writing the slots read before
        // the removal), the deletion is applied when its writes are done; a pending reindexing of the removed form is cancelled
        getIndexToLunchLock( nIdForm ).set( false );
        _setFormToDelete.add( nIdForm );
        processFormDeletion( dataSource, nIdForm );
    }

    /**
     * Apply a pending removal of the form now if no reindexing of the form is running; otherwise the running reindexing applies it when its
     * writes are done
     *
     * @param dataSource
     *            the data source
     * @param nIdForm
     *            the form id
     */
    private static void processFormDeletion( DataSource dataSource, int nIdForm )
    {
        AtomicBoolean bIndexIsRunning = getIndexRuningLock( nIdForm );
        if ( _setFormToDelete.contains( nIdForm ) && bIndexIsRunning.compareAndSet( false, true ) )
        {
            try
            {
                deletePendingSlots( dataSource, nIdForm );
            }
            finally
            {
                bIndexIsRunning.set( false );
            }
        }
    }

    /**
     * Delete the slots of the form if its removal is pending. Must be called while holding the reindexing lock of the form. A deletion still in
     * version conflict is tried once more.
     *
     * @param dataSource
     *            the data source
     * @param nIdForm
     *            the form id
     */
    private static void deletePendingSlots( DataSource dataSource, int nIdForm )
    {
        if ( _setFormToDelete.remove( nIdForm ) )
        {
            for ( int nAttempt = 1; nAttempt <= FORM_DELETION_ATTEMPTS; nAttempt++ )
            {
                try
                {
                    List<Integer> listActions = PendingIndexActions.begin( List.of( PendingIndexActions.key( PendingIndexActions.FORM, nIdForm ) ) );
                    _formSlotsIndex.deleteSlots( dataSource, nIdForm );
                    PendingIndexActions.done( listActions );
                    AppointmentIndexLog.answered( Operation.SLOT_REMOVAL );
                    return;
                }
                catch( ElasticClientException e )
                {
                    if ( nAttempt == FORM_DELETION_ATTEMPTS || AppointmentIndexLog.isOutage( e ) )
                    {
                        AppointmentIndexLog.removalFailed( Operation.SLOT_REMOVAL, "slots of the form " + nIdForm, e );
                        return;
                    }
                }
            }
        }
    }

    /**
     * Reindex list of slot
     * 
     * @param queueSlotToIndex
     *            the queue of slot id
     * @param nIdSlot
     *            the id slot
     * @param dataSource
     *            the dataSource
     * @throws ElasticClientException
     *             the Exception
     */
    private static void indexListSlot( Queue<Integer> queueSlotToIndex, int nIdSlot, DataSource dataSource ) throws ElasticClientException
    {

        List<Integer> listIdSlot = new ArrayList<>( );
        if ( !queueSlotToIndex.contains( nIdSlot ) )
            queueSlotToIndex.add( nIdSlot );
        while ( !queueSlotToIndex.isEmpty( ) && listIdSlot.size( ) <= _nBatchSize )
        {
            listIdSlot.add( queueSlotToIndex.poll( ) );
        }
        indexListSlot( listIdSlot, dataSource );
    }

    /**
     * Index slots. The slots removed meanwhile, or whose form has been removed, are left out. When a reindexing of the form is pending, it may have read the
     * slot before its change and write it later : the slot is written, but its action stays in the queue to write it again after the reindexing.
     *
     * @param listIdSlot
     *            the ids of the slots
     * @param dataSource
     *            the data source
     * @throws ElasticClientException
     *             if the indexing fails
     */
    private static void indexListSlot( List<Integer> listIdSlot, DataSource dataSource ) throws ElasticClientException
    {
        Map<Integer, Integer> mapIdForm = new HashMap<>( );
        List<Integer> listActions = PendingIndexActions
                .begin( listIdSlot.stream( ).map( nIdSlot -> PendingIndexActions.key( PendingIndexActions.SLOT, nIdSlot ) ).collect( Collectors.toList( ) ) );
        List<DataObject> listObjects = _formSlotsIndex.readSlots( listIdSlot, mapIdForm );
        if ( listObjects.isEmpty( ) )
        {
            PendingIndexActions.done( listActions );
            return;
        }
        Set<Integer> setIdForm = new HashSet<>( mapIdForm.values( ) );
        boolean bWakeUp = false;
        try
        {
            Set<Integer> setReindexed = PendingIndexActions.findReindexedForms( setIdForm );
            _formSlotsIndex.writeSlots( dataSource, listObjects );
            bWakeUp = PendingIndexActions.doneSlots( listActions, mapIdForm, setReindexed );
            AppointmentIndexLog.answered( Operation.SLOT_WRITE );
        }
        finally
        {
            setIdForm.forEach( nIdForm -> deleteSlotsOfRemovedForm( dataSource, nIdForm ) );
        }
        wakeUp( bWakeUp );
    }

    /**
     * Build list of AppointmentSlotDataObject
     * 
     * @param lisIdSlot
     *            the list of id slot
     * @param mapIdForm
     *            filled with the id of the form of each slot
     * @return the list of AppointmentSlotDataObject
     */
    private static List<DataObject> builAppointmentSlotDataObject( List<Integer> lisIdSlot, Map<Integer, Integer> mapIdForm )
    {

        List<DataObject> collResult = new ArrayList<>( );
        Map<Integer, Category> mapCategory = CategoryHome.findAllCategories( ).stream( ).collect( Collectors.toMap( Category::getIdCategory, cat -> cat ) );
        Map<Integer, AppointmentFormDTO> mapForm = new HashMap<>( );

        for ( int nIdSlot : lisIdSlot )
        {

            Slot slot = SlotService.findSlotById( nIdSlot );
            if ( slot == null )
            {
                continue;
            }
            AppointmentFormDTO appointmentForm = mapForm.computeIfAbsent( slot.getIdForm( ), FormService::buildAppointmentFormWithoutReservationRule );
            if ( appointmentForm != null )
            {
                mapIdForm.put( nIdSlot, slot.getIdForm( ) );
                collResult.add( new AppointmentSlotDataObject( appointmentForm, slot, AppointmentSlotUtil.INSTANCE_NAME,
                        mapCategory.get( appointmentForm.getIdCategory( ) ) ) );
            }
        }

        return collResult;
    }

    private static synchronized AtomicBoolean getIndexRuningLock( int nkey )
    {
        _lockIndexerIsRuning.putIfAbsent( nkey, new AtomicBoolean( false ) );
        return _lockIndexerIsRuning.get( nkey );
    }

    private static synchronized AtomicBoolean getIndexToLunchLock( int nkey )
    {
        _lockIndexToLunch.putIfAbsent( nkey, new AtomicBoolean( false ) );
        return _lockIndexToLunch.get( nkey );
    }


    /**
     * A call to Elastic
     */
    @FunctionalInterface
    interface ElasticCall
    {
        /**
         * Run the call
         *
         * @throws ElasticClientException
         *             if Elastic reports an error
         */
        void run( ) throws ElasticClientException;
    }

    /**
     * Replace the documents of a form: delete the documents matching the query, then index the current slots.
     * A deletion that ends in error (for instance documents still in version conflict after the passes of the library,
     * i.e. rewritten meanwhile by a concurrent indexing) does not stop the indexing: the slots are indexed by their
     * document id, so the remaining documents are overwritten with the current data instead of the form being left
     * without slots in the index.
     *
     * @param nIdForm
     *            the id of the form
     * @param delete
     *            the deletion of the documents of the form
     * @param insert
     *            the indexing of the current slots
     * @throws ElasticClientException
     *             if the indexing fails
     */
    static void replaceDocuments( int nIdForm, ElasticCall delete, ElasticCall insert ) throws ElasticClientException
    {
        ElasticClientException deletionFailure = null;
        try
        {
            delete.run( );
        }
        catch( ElasticClientException e )
        {
            deletionFailure = e;
        }
        insert.run( );
        if ( deletionFailure != null )
        {
            // written after the indexing only: during an outage the indexing fails too and its failure is the one to write
            LOGGER.warn( "The documents of the form {} could not all be deleted before its reindexing, the slots are indexed anyway ({})", nIdForm,
                    RepeatedErrorLog.describe( deletionFailure ) );
        }
    }

    /**
     * The readings of the slots of a form and their writes in the index
     */
    interface FormSlotsIndex
    {
        /**
         * Read a form
         *
         * @param nIdForm
         *            the form id
         * @return the form, null if it no longer exists
         */
        default AppointmentFormDTO readForm( int nIdForm )
        {
            return FormService.buildAppointmentFormWithoutReservationRule( nIdForm );
        }

        /**
         * Replace the documents of the form by its current slots
         *
         * @param dataSource
         *            the data source
         * @param apptFormDTO
         *            the form
         * @param sbuilderLogs
         *            the logs
         * @throws ElasticClientException
         *             if the indexing fails
         */
        void reindex( DataSource dataSource, AppointmentFormDTO apptFormDTO, StringBuilder sbuilderLogs ) throws ElasticClientException;

        /**
         * Delete the documents of the form
         *
         * @param dataSource
         *            the data source
         * @param nIdForm
         *            the form id
         * @throws ElasticClientException
         *             if the deletion fails
         */
        void deleteSlots( DataSource dataSource, int nIdForm ) throws ElasticClientException;

        /**
         * Replace the documents of the form between two dates by its current slots
         *
         * @param dataSource
         *            the data source
         * @param apptFormDTO
         *            the form
         * @param startingDate
         *            the first date
         * @param endingDate
         *            the last date
         * @param sbuilderLogs
         *            the logs
         * @throws ElasticClientException
         *             if the indexing fails
         */
        default void reindexRange( DataSource dataSource, AppointmentFormDTO apptFormDTO, LocalDate startingDate, LocalDate endingDate,
                StringBuilder sbuilderLogs ) throws ElasticClientException
        {
            Collection<DataObject> collResult = new ArrayList<>( );
            Category category = CategoryHome.findByPrimaryKey( apptFormDTO.getIdCategory( ) );
            List<Slot> listSlots = SlotService.buildListSlot( apptFormDTO.getIdForm( ), WeekDefinitionService.findAllWeekDefinition( apptFormDTO.getIdForm( ) ),
                    startingDate, endingDate );

            for ( Slot appointmentSlot : listSlots )
            {
                collResult.add( new AppointmentSlotDataObject( apptFormDTO, appointmentSlot, AppointmentSlotUtil.INSTANCE_NAME, category ) );
            }

            String strQuery = AppointmentSlotUtil.buildQueryDateRange( apptFormDTO.getIdForm( ),
                    Timestamp.valueOf( startingDate.atStartOfDay( ) ).getTime( ), Timestamp.valueOf( endingDate.atTime( LocalTime.MAX ) ).getTime( ) );
            replaceDocuments( apptFormDTO.getIdForm( ), ( ) -> DataSourceService.deleteByQuery( dataSource, strQuery ),
                    ( ) -> DataSourceService.processIncrementalIndexing( sbuilderLogs, dataSource, collResult ) );
        }

        /**
         * Read slots
         *
         * @param listIdSlot
         *            the ids of the slots
         * @param mapIdForm
         *            filled with the id of the form of each slot that still exists
         * @return the documents of the slots that still exist
         */
        default List<DataObject> readSlots( List<Integer> listIdSlot, Map<Integer, Integer> mapIdForm )
        {
            return builAppointmentSlotDataObject( listIdSlot, mapIdForm );
        }

        /**
         * Write the documents of slots
         *
         * @param dataSource
         *            the data source
         * @param listObjects
         *            the documents
         * @throws ElasticClientException
         *             if the indexing fails
         */
        default void writeSlots( DataSource dataSource, List<DataObject> listObjects ) throws ElasticClientException
        {
            StringBuilder builder = new StringBuilder( );
            DataSourceService.processIncrementalIndexing( builder, dataSource, listObjects );
            LOGGER.debug( builder );
        }
    }

    /**
     * The writes of the slots of a form in Elastic
     */
    static class ElasticFormSlotsIndex implements FormSlotsIndex
    {
        @Override
        public void reindex( DataSource dataSource, AppointmentFormDTO apptFormDTO, StringBuilder sbuilderLogs ) throws ElasticClientException
        {
            Collection<DataObject> collResult = new ArrayList<>( );
            Category category = CategoryHome.findByPrimaryKey( apptFormDTO.getIdCategory( ) );
            List<Slot> listSlots = AppointmentSlotUtil.getAllSlots( apptFormDTO );

            for ( Slot appointmentSlot : listSlots )
            {
                collResult.add( new AppointmentSlotDataObject( apptFormDTO, appointmentSlot, AppointmentSlotUtil.INSTANCE_NAME, category ) );
            }

            String strQuery = AppointmentSlotUtil.buildQuery( apptFormDTO.getIdForm( ) );
            replaceDocuments( apptFormDTO.getIdForm( ), ( ) -> DataSourceService.deleteByQuery( dataSource, strQuery ),
                    ( ) -> DataSourceService.processIncrementalIndexing( sbuilderLogs, dataSource, collResult ) );
        }

        @Override
        public void deleteSlots( DataSource dataSource, int nIdForm ) throws ElasticClientException
        {
            DataSourceService.deleteByQuery( dataSource, AppointmentSlotUtil.buildQuery( nIdForm ) );
        }
    }
}
